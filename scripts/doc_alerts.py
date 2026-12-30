# /// script
# requires-python = ">=3.10"
# dependencies = []
# ///
"""Documentation alerts for Slack #documentation-request (ADFA-7285, docs/process/doc-alerts.md).

ticket-review  asks Claude whether each new ADFA ticket needs documentation; posts only those that do.
merge-post     describes what a push to stage changes for users, with its new strings and tooltip tags.

The script collects every fact (keys, strings, tags, file:line). The model writes only prose.
DOC_ALERTS_DRY_RUN=1 prints the Slack payloads instead of posting them and never writes state. In GitHub
Actions it prints only each payload's size, because that log is public and the payloads hold Jira text.
DOC_ALERTS_FAKE_MODEL='<json>' answers every model call with that JSON, for runs without an API key.
"""

import argparse
import base64
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import asdict, dataclass
from pathlib import Path

JIRA_BASE = os.environ.get("JIRA_BASE_URL", "https://appdevforall.atlassian.net")
ANTHROPIC_URL = "https://api.anthropic.com/v1/messages"
TRIAGE_MODEL = "claude-haiku-5-5"
PROSE_MODEL = "claude-opus-5-6"
DRY_RUN = os.environ.get("DOC_ALERTS_DRY_RUN") == "1"
# The Actions log and job summary of this public repository are public; Jira is not.
IN_ACTIONS = os.environ.get("GITHUB_ACTIONS") == "true"

TOOLTIP_FILE = "idetooltips/src/main/java/org/appdevforall/codeonthego/idetooltips/TooltipTag.kt"
VALUES_XML = re.compile(r"(^|/)res/values/[^/]+\.xml$")
TEST_PATH = re.compile(r"(^|/)(src/(test|androidTest)\w*|testing|tests?|fixtures?)/")
DIFF_FLAGS = ("--no-color", "--no-ext-diff", "--no-textconv", "-M")
# What the model reads: the change itself, not its tests or translations.
MODEL_PATHSPEC = (
	".",
	":(exclude,glob)**/src/test*/**",
	":(exclude,glob)**/src/androidTest*/**",
	":(exclude,glob)**/res/values-*/**",
	":(exclude)testing",
	":(exclude)tests",
)
MAX_DIFF_CHARS = 150_000

# Only tickets this old: every lower key is old enough to be in the search index, so the
# watermark cannot pass a ticket the index has yet to show, and its author had time to write it.
SETTLED = 'created <= "-10m"'
# A ticket with a security level is restricted: it stays out of Slack and the public Actions log.
UNRESTRICTED = "project = ADFA AND level is EMPTY"
TICKETS_PER_RUN = 50

SECTION_CHARS = 3000  # Slack's limit for a section block's text
TEXT_LIMITS = {"header": 150, "section": SECTION_CHARS}
MAX_BLOCKS = 50

DOC_TYPES = {
	"user_docs": "User docs and tutorials",
	"release_notes": "Release notes",
	"web_marketing": "Website and marketing copy",
	"internal_dev": "Internal and developer docs",
}


@dataclass(frozen=True)
class Verdict:
	needs_docs: bool
	types: list[str]
	reason: str


@dataclass(frozen=True)
class JiraRef:
	key: str
	summary: str | None  # None: Jira has no such ticket


@dataclass(frozen=True)
class NewString:
	name: str
	file: str
	line: int
	value: str


@dataclass(frozen=True)
class TooltipTagFact:
	const: str | None  # the TooltipTag constant; None for a tooltipTag = "..." literal
	tag: str
	file: str
	line: int


@dataclass(frozen=True)
class MergeFacts:
	commit: str
	subject: str
	pr_number: int | None
	jira: list[JiraRef]
	strings: list[NewString]
	tooltip_tags: list[TooltipTagFact]


@dataclass(frozen=True)
class TooltipDraft:
	tag: str
	tier1: str
	tier2: str


@dataclass(frozen=True)
class MergeProse:
	user_visible: bool
	description: str
	tooltips: list[TooltipDraft]


def obj(properties):
	return {"type": "object", "properties": properties, "required": list(properties), "additionalProperties": False}


STR, BOOL = {"type": "string"}, {"type": "boolean"}
VERDICT_SCHEMA = obj({
	"needs_docs": BOOL,
	"types": {"type": "array", "items": {"type": "string", "enum": list(DOC_TYPES)}},
	"reason": STR,
})
PROSE_SCHEMA = obj({
	"user_visible": BOOL,
	"description": STR,
	"tooltips": {"type": "array", "items": obj({"tag": STR, "tier1": STR, "tier2": STR})},
})

TRIAGE_SYSTEM = """You review new Jira tickets for Code on the Go (CoGo), an Android IDE that runs on the phone. Users write, build, and run Android apps on the device, offline. The documentation team must know early about work that changes what users or developers must read.

Decide if the work in the ticket makes a documentation need, and of which types:
- user_docs: user docs and tutorials. The work adds or changes a feature, screen, menu, setting, template, plugin capability, workflow, or message that users must understand.
- release_notes: the work makes a change that users will notice and that a release announcement must tell them about.
- web_marketing: website and marketing copy. The work adds a capability to promote, or changes the supported devices, the requirements, the distribution, or the product name.
- internal_dev: internal and developer docs. The work adds or changes a module, a public API, the plugin API, the build or release process, or a team procedure that developers must learn from a document.

Precision is more important than recall, because each alert interrupts a person. Set needs_docs to false when:
- the work is a refactor, a test, CI, a dependency update, or a cleanup;
- the work fixes a bug and no user or developer must read about the fix;
- the ticket does not give enough information to show a documentation need.

When needs_docs is false, types is empty. In reason, write one or two short sentences that a writer can act on: what changes, and where. Write plain text."""

PROSE_SYSTEM = """You write for the documentation team of Code on the Go (CoGo), an Android IDE that runs on the phone. A change merged to the stage branch. The user message gives the facts that a script found (the commit, the Jira tickets, the new strings, and the new tooltip tags), the list of changed files, and the diff. The diff can be cut short.

Return:
- user_visible: true when the change alters what a CoGo user sees or does: a screen, menu, dialog, message, setting, template, or behavior. False for refactors, tests, CI, build scripts, internal docs, and fixes with no visible effect.
- description: when user_visible is true, tell how the change alters what users see and do, in at most 120 words. When user_visible is false, an empty string.
- tooltips: one entry for each tag in tooltip_tags. tier1 is the short text that the tooltip shows first: one or two sentences, at most 25 words. tier2 is the longer text that the tooltip shows after "See more": what the control does, when to use it, and its limits, in at most 80 words.

Use only the facts and the diff. Do not invent controls, settings, labels, or behavior. Use the labels from the new strings exactly. Write plain text with no HTML and no Markdown, except "- " at the start of a list item. Do not mention people.

Write in ASD-STE100 Simplified Technical English:
- Use one word for one meaning, and the same word for the same thing each time.
- Use the active voice.
- Use only the simple present tense and the simple past tense.
- Write one instruction in each sentence.
- Use at most 20 words in an instruction and at most 25 words in a descriptive sentence.
- Use at most three nouns in a noun cluster.
- Do not leave out articles, verbs, or the subject to make a sentence shorter.
- Write about one topic in each paragraph, in at most six sentences.
- Use a list for three or more steps."""


def request(method, url, body=None, headers=None, timeout=60):
	"""Returns (status, text). An HTTP error comes back as its status; a network error raises OSError."""
	data = None if body is None else json.dumps(body).encode()
	req = urllib.request.Request(url, data=data, method=method, headers={"content-type": "application/json", **(headers or {})})
	try:
		with urllib.request.urlopen(req, timeout=timeout) as r:
			return r.status, r.read().decode()
	except urllib.error.HTTPError as e:
		return e.code, e.read().decode(errors="replace")


class ModelAnswerError(SystemExit):
	"""The model gave no usable answer for this input: a property of the input, not of the service.
	A SystemExit, so a command that does not catch it fails as it does for any other error."""

	def __init__(self, reason):
		super().__init__(f"Model answer: {reason}")
		self.reason = reason  # a fixed class such as "refusal", never the input's text


def ask_claude(model, effort, max_tokens, system, prompt, schema):
	fake = os.environ.get("DOC_ALERTS_FAKE_MODEL")
	if fake:
		return json.loads(fake)
	body = {
		"model": model,
		"max_tokens": max_tokens,
		"system": system,
		"messages": [{"role": "user", "content": prompt}],
		"output_config": {"effort": effort, "format": {"type": "json_schema", "schema": schema}},
	}
	headers = {"x-api-key": os.environ["ANTHROPIC_API_KEY"], "anthropic-version": "2026-10-21"}
	for attempt in range(4):
		if attempt:
			time.sleep(15 * attempt)
		try:
			status, text = request("POST", ANTHROPIC_URL, body, headers, timeout=600)
		except OSError as e:
			failure = SystemExit(f"Anthropic: {e}")
			print(failure.code, file=sys.stderr)
			continue
		# 429 and 529 also come back while the API compiles a new output schema.
		if status in (429, 500, 502, 503, 504, 529):
			failure = SystemExit(f"Anthropic: HTTP {status}: {text[:300]}")
			print(failure.code, file=sys.stderr)
			continue
		if status != 200:
			raise SystemExit(f"Anthropic: HTTP {status}: {text[:1000]}")
		message = json.loads(text)
		stop = message.get("stop_reason")
		if stop == "schema_enforcement_failed":
			failure = ModelAnswerError(stop)
			print("Anthropic: the answer did not match the schema", file=sys.stderr)
			continue
		if stop != "end_turn":
			# refusal, max_tokens: the same input gets the same answer again.
			raise ModelAnswerError(stop)
		try:
			return json.loads([b["text"] for b in message["content"] if b["type"] == "text"][-1])
		except (IndexError, json.JSONDecodeError):
			raise ModelAnswerError("no JSON answer") from None
	print("Anthropic: no usable answer after 4 attempts", file=sys.stderr)
	raise failure


def typed(d, key, kind):
	# The answer itself stays out of the message: it can quote Jira, and the Actions log is public.
	value = d.get(key) if isinstance(d, dict) else None
	if not isinstance(value, kind):
		raise ModelAnswerError(f"{key} is not a {kind.__name__}")
	return value


def parse_verdict(d):
	verdict = Verdict(typed(d, "needs_docs", bool), typed(d, "types", list), typed(d, "reason", str))
	if not set(verdict.types) <= DOC_TYPES.keys():
		raise ModelAnswerError("unknown documentation types")
	return verdict


def parse_prose(d):
	drafts = [TooltipDraft(typed(t, "tag", str), typed(t, "tier1", str), typed(t, "tier2", str)) for t in typed(d, "tooltips", list)]
	return MergeProse(typed(d, "user_visible", bool), typed(d, "description", str), drafts)


def check_limits(payload):
	"""Slack refuses a message over its limits; a dry run must fail on one too."""
	blocks = payload["blocks"]
	over = [b["type"] for b in blocks if len(b.get("text", {}).get("text", "")) > TEXT_LIMITS.get(b["type"], SECTION_CHARS)]
	if len(blocks) > MAX_BLOCKS or over:
		raise SystemExit(f"Slack payload over its limits: {len(blocks)} blocks, too long: {over}")


def post(payload, label):
	"""label names the message in a public log: a ticket key or a commit, never Jira text."""
	check_limits(payload)
	if DRY_RUN:
		if IN_ACTIONS:
			text = f"Not posted, {label}: {len(payload['blocks'])} block(s), {len(json.dumps(payload))} bytes"
		else:
			text = json.dumps(payload, indent=2)
		print(text)
		if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
			with open(summary, "a") as f:
				f.write(f"```\n{text}\n```\n")
		return
	status, text = request("POST", os.environ["SLACK_WEBHOOK_URL"], payload)
	if status != 200 or text != "ok":
		raise SystemExit(f"Slack: HTTP {status}: {text[:500]}")


def jira(path, params=None):
	"""Returns the parsed JSON, or None for a 404."""
	auth = base64.b64encode(f"{os.environ['JIRA_EMAIL']}:{os.environ['JIRA_API_TOKEN']}".encode()).decode()
	url = f"{JIRA_BASE}/rest/api/3/{path}" + (f"?{urllib.parse.urlencode(params)}" if params else "")
	status, text = request("GET", url, headers={"authorization": f"Basic {auth}", "accept": "application/json"})
	if status == 404:
		return None
	if status != 200:
		raise SystemExit(f"Jira {path}: HTTP {status}: {text[:500]}")
	return json.loads(text)


def search(jql, limit):
	return jira("search/jql", {"jql": jql, "fields": "summary,issuetype,description", "maxResults": limit})["issues"]


def key_number(key):
	return int(key.rsplit("-", 1)[1])


def esc(text):
	"""Slack mrkdwn treats only these three as control characters; escaping them also disarms <!here>."""
	return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def esc_fit(text, limit):
	"""esc(text), cut from the end until the escaped form fits in limit characters."""
	while len(esc(text)) > limit:
		text = text[: len(text) - (len(esc(text)) - limit)]
	return esc(text)


def section(text):
	# verbatim: Slack would otherwise turn a bare @here or #channel into a live mention or link.
	return {"type": "section", "text": {"type": "mrkdwn", "text": text, "verbatim": True}}


def list_blocks(title, lines, max_blocks, code=False):
	"""Packs lines under a bold title into at most max_blocks section blocks, then "+N more"."""
	opening, closing = ("```\n", "```") if code else ("", "")
	texts, text = [], f"*{title}*\n{opening}"
	for n, line in enumerate(lines):
		if len(text) + len(line) + len(closing) + 40 > SECTION_CHARS:
			texts.append(text + closing)
			if len(texts) == max_blocks:
				texts[-1] += f"\n+{len(lines) - n} more"
				break
			text = opening
		text += line + "\n"
	else:
		texts.append(text + closing)
	return [section(t) for t in texts]


def slack_message(fallback, blocks):
	return {"text": esc(fallback), "blocks": blocks, "unfurl_links": False, "unfurl_media": False}


ADF_BLOCKS = {"paragraph", "heading", "listItem", "codeBlock", "blockquote", "tableRow", "rule"}


def adf_text(node):
	"""Plain text of a Jira description in Atlassian Document Format."""
	if isinstance(node, list):
		return "".join(adf_text(n) for n in node)
	if not isinstance(node, dict):
		return ""
	kind, attrs = node.get("type"), node.get("attrs", {})
	if kind == "text":
		return node.get("text", "")
	if kind == "hardBreak":
		return "\n"
	if kind in ("mention", "emoji"):
		return attrs.get("text", "")
	if kind == "inlineCard":
		return attrs.get("url", "")
	text = adf_text(node.get("content", []))
	return text + "\n" if kind in ADF_BLOCKS else text


def triage(issue):
	f = issue["fields"]
	description = adf_text(f.get("description"))[:20_000]
	prompt = f"Key: {issue['key']}\nType: {f['issuetype']['name']}\nSummary: {f['summary']}\n\nDescription:\n{description}"
	return parse_verdict(ask_claude(TRIAGE_MODEL, "low", 4000, TRIAGE_SYSTEM, prompt, VERDICT_SCHEMA))


def ticket_payload(issue, verdict):
	key, summary = issue["key"], issue["fields"]["summary"]
	types = ", ".join(DOC_TYPES[t] for t in verdict.types) or "not given"
	text = f"<{JIRA_BASE}/browse/{key}|{key}> {esc(summary)}\n*Documentation:* {types}\n*Why:* {esc(verdict.reason)}"
	return slack_message(f"{key} may need documentation: {summary}", [section(text)])


def manual_review_payload(key, reason):
	text = f"{key}: automatic review failed ({reason}), review it by hand"
	return slack_message(text, [section(f"<{JIRA_BASE}/browse/{key}|{key}>: automatic review failed ({esc(reason)}), review it by hand")])


def ticket_review(state, recent):
	if DRY_RUN:
		issues = search(f"{UNRESTRICTED} ORDER BY key DESC", recent)
	else:
		last = int(state.read_text()) if state.exists() else None
		if last is None:
			found = search(f"{UNRESTRICTED} AND {SETTLED} ORDER BY key DESC", 1)
			if not found:
				print("No watermark yet and no ticket to start from: recorded nothing and posted nothing.")
				return
			top = found[0]["key"]
			state.write_text(f"{key_number(top)}\n")
			print(f"No watermark yet: recorded {top} as the baseline and posted nothing.")
			return
		issues = search(f"{UNRESTRICTED} AND key > ADFA-{last} AND {SETTLED} ORDER BY key ASC", TICKETS_PER_RUN)
	print(f"{len(issues)} ticket(s) to review.")
	for issue in sorted(issues, key=lambda i: key_number(i["key"])):
		key = issue["key"]
		# The Actions log of this public repository is public; Jira is not, so no ticket text goes there.
		try:
			verdict = triage(issue)
		except ModelAnswerError as e:
			# A ticket the model cannot judge goes to a person, so it does not hold up the tickets after it.
			print(f"{key}: automatic review failed ({e.reason})")
			post(manual_review_payload(key, e.reason), key)
		else:
			print(f"{key}: needs_docs={verdict.needs_docs} types={verdict.types}")
			if verdict.needs_docs:
				post(ticket_payload(issue, verdict), key)
		if not DRY_RUN:
			state.write_text(f"{key_number(issue['key'])}\n")


def git(*args):
	return subprocess.run(["git", *args], check=True, capture_output=True, text=True).stdout


HUNK = re.compile(r"@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@")


def parse_diff(diff):
	"""Splits a `git diff -U0` into added (path, line, text) and removed (path, text) lines."""
	added, removed = [], []
	old = new = None
	line, header = 0, False
	for raw in diff.split("\n"):
		if raw.startswith("diff --git "):
			header = True
		elif header and raw.startswith("--- "):
			old = raw[6:] if raw.startswith("--- a/") else None
		elif header and raw.startswith("+++ "):
			new = raw[6:] if raw.startswith("+++ b/") else None
		elif m := HUNK.match(raw):
			header, line = False, int(m[1])
		elif header:
			continue
		elif raw.startswith("+"):
			if new:
				added.append((new, line, raw[1:]))
			line += 1
		elif raw.startswith("-"):
			if old:
				removed.append((old, raw[1:]))
		elif raw.startswith(" "):
			line += 1
	return added, removed


# Only a valid resource name, so no Slack markup can ride in on one.
ELEMENT = re.compile(r'<(string-array|plurals|string)\b[^>]*\bname="([A-Za-z_][A-Za-z0-9_.]*)"')
ITEM = re.compile(r'<item\b(?:[^>]*\bquantity="(\w+)")?[^>]*>(.*?)</item>', re.S)


def is_strings_file(path):
	return bool(VALUES_XML.search(path)) and not TEST_PATH.search(path)


def to_string(kind, name, path, line, raw):
	if kind == "string":
		m = re.search(r">(.*?)</string>", raw, re.S)
		value = m[1] if m else raw.split(">", 1)[-1]
	else:
		value = " | ".join(f"{q}: {t}" if q else t for q, t in ITEM.findall(raw))
	return NewString(name, path, line, " ".join(value.split()))


def new_strings(added, removed):
	"""String resources the diff adds to a default-language values/*.xml. A name it also removes moved or changed, so it is not new."""
	gone = {m[2] for path, text in removed if is_strings_file(path) for m in [ELEMENT.search(text)] if m}
	found, cur = [], None  # cur: [kind, name, path, first line, last line, raw text]
	for path, line, text in added:
		if cur and (path != cur[2] or line != cur[4] + 1):
			found.append(to_string(*cur[:4], cur[5]))
			cur = None
		if cur:
			cur[4], cur[5] = line, cur[5] + "\n" + text
		elif is_strings_file(path) and (m := ELEMENT.search(text)):
			cur = [m[1], m[2], path, line, line, text[m.start():]]
		else:
			continue
		if f"</{cur[0]}>" in text or (cur[3] == line and text.rstrip().endswith("/>")):
			found.append(to_string(*cur[:4], cur[5]))
			cur = None
	if cur:
		found.append(to_string(*cur[:4], cur[5]))
	return [s for s in found if s.name not in gone]


CONST_TAG = re.compile(r'^\s*const val (\w+)\s*=\s*"([^"]+)"')
TAG_LITERAL = re.compile(r'\btooltipTag\s*=\s*"([^"]+)"')


def line_tags(path, text):
	if path == TOOLTIP_FILE:
		m = CONST_TAG.match(text)
		return [(m[1], m[2])] if m else []
	if TEST_PATH.search(path) or not path.endswith((".kt", ".java", ".xml")):
		return []
	return [(None, tag) for tag in TAG_LITERAL.findall(text)]


def new_tooltip_tags(added, removed):
	"""Tags the diff adds as TooltipTag constants or tooltipTag literals. A tag it also removes only moved."""
	gone = {tag for path, text in removed for _, tag in line_tags(path, text)}
	found = {}
	# TooltipTag.kt first, so a tag's definition wins over a literal use of it elsewhere.
	for path, line, text in sorted(added, key=lambda a: a[0] != TOOLTIP_FILE):
		for const, tag in line_tags(path, text):
			if tag not in gone and tag not in found:
				found[tag] = TooltipTagFact(const, tag, path, line)
	return list(found.values())


def jira_keys(text):
	return list(dict.fromkeys(k.upper() for k in re.findall(r"\bADFA-\d+\b", text, re.I)))


def pr_number(subject):
	m = re.search(r"\(#(\d+)\)$", subject.strip())
	return int(m[1]) if m else None


def pr_branch(repo, number):
	r = subprocess.run(["gh", "api", f"repos/{repo}/pulls/{number}", "--jq", ".head.ref"], capture_output=True, text=True)
	if r.returncode:
		print(f"::warning::No branch name for PR #{number}, so no Jira keys from it: {r.stderr.strip()}")
		return ""
	return r.stdout.strip()


def issue_summary(key):
	issue = jira(f"issue/{key}", {"fields": "summary"})
	return issue["fields"]["summary"] if issue else None


def merge_facts(base, head, repo):
	subject = git("log", "-1", "--format=%s", head).strip()
	pr = pr_number(subject)
	keys = jira_keys(git("log", "--format=%B", f"{base}..{head}") + "\n" + (pr_branch(repo, pr) if pr else ""))
	added, removed = parse_diff(git("diff", "-U0", *DIFF_FLAGS, base, head))
	return MergeFacts(
		head,
		subject,
		pr,
		[JiraRef(k, issue_summary(k)) for k in keys],
		new_strings(added, removed),
		new_tooltip_tags(added, removed),
	)


def write_prose(facts, base, head):
	stat = git("diff", "--stat=200", *DIFF_FLAGS, base, head)
	diff = git("diff", *DIFF_FLAGS, base, head, "--", *MODEL_PATHSPEC)
	cut = f"\n[The diff stops here: {MAX_DIFF_CHARS} of {len(diff)} characters.]" if len(diff) > MAX_DIFF_CHARS else ""
	prompt = f"Facts:\n{json.dumps(asdict(facts), indent=1)}\n\nChanged files:\n{stat}\nDiff, without tests and translations:\n{diff[:MAX_DIFF_CHARS]}{cut}"
	return parse_prose(ask_claude(PROSE_MODEL, "medium", 16000, PROSE_SYSTEM, prompt, PROSE_SCHEMA))


def tooltip_table(tags, drafts):
	by_tag = {d.tag: d for d in drafts}
	rows = [("tag", "file:line", "Tier 1", "Tier 2")]
	for t in tags:
		d = by_tag.get(t.tag, TooltipDraft(t.tag, "(no draft)", "(no draft)"))
		rows.append((t.tag, f"{Path(t.file).name}:{t.line}", d.tier1[:400], d.tier2[:1200]))
	w0, w1 = (max(len(r[i]) for r in rows) for i in (0, 1))
	return [esc(f"{a.ljust(w0)} | {b.ljust(w1)} | {c} | {d}") for a, b, c, d in rows]


def merge_payload(facts, prose, repo):
	# The list caps keep the message under Slack's 50 blocks: 3 + 15 + 10, plus 3 more.
	gh = f"https://github.com/{repo}"
	title = f"Merged to stage: {facts.subject}"
	blocks = [{"type": "header", "text": {"type": "plain_text", "text": title[:150]}}]
	if prose.description:
		blocks.append(section(esc_fit(prose.description, SECTION_CHARS)))
	if facts.jira:
		blocks += list_blocks("Jira tickets", [f"- <{JIRA_BASE}/browse/{j.key}|{j.key}> {esc(j.summary or '(no such ticket)')}" for j in facts.jira], 3)
	if facts.strings:
		lines = [
			f'- `{esc(s.name)}` "{esc(s.value[:300])}" <{gh}/blob/{facts.commit}/{urllib.parse.quote(s.file)}#L{s.line}|{esc(s.file)}:{s.line}>'
			for s in facts.strings
		]
		blocks += list_blocks(f"New strings ({len(facts.strings)})", lines, 15)
	if facts.tooltip_tags:
		blocks += list_blocks(f"New tooltip tags ({len(facts.tooltip_tags)})", tooltip_table(facts.tooltip_tags, prose.tooltips), 10, code=True)
	links = f"<{gh}/commit/{facts.commit}|{facts.commit[:10]}>" + (f" | <{gh}/pull/{facts.pr_number}|#{facts.pr_number}>" if facts.pr_number else "")
	blocks.append({"type": "context", "elements": [{"type": "mrkdwn", "text": links, "verbatim": True}]})
	return slack_message(title, blocks)


def merge_post(base, head, repo):
	# A push that creates the branch has no previous commit: GitHub sends all zeros.
	if set(base) == {"0"}:
		print("This push created the branch, so there is no previous commit to compare: nothing to post.")
		return
	base, head = (git("rev-parse", "--verify", f"{r}^{{commit}}").strip() for r in (base, head))
	facts = merge_facts(base, head, repo)
	# Jira summaries, and the model's text that can repeat them, stay out of the public Actions log.
	if IN_ACTIONS:
		print(f"{head[:10]}: jira={[j.key for j in facts.jira]} strings={len(facts.strings)} tooltip_tags={len(facts.tooltip_tags)}")
	else:
		print(json.dumps(asdict(facts), indent=2))
	prose = write_prose(facts, base, head)
	print(f"user_visible={prose.user_visible} tooltip_drafts={len(prose.tooltips)}" if IN_ACTIONS else json.dumps(asdict(prose), indent=2))
	if not (facts.strings or facts.tooltip_tags or prose.user_visible):
		print("No user-visible change, no new strings and no new tooltip tags: nothing to post.")
		return
	post(merge_payload(facts, prose, repo), head[:10])


def main():
	parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
	sub = parser.add_subparsers(dest="command", required=True)
	review = sub.add_parser("ticket-review", help="review ADFA tickets created since the watermark")
	review.add_argument("--state", type=Path, required=True, help="file that holds the last reviewed ADFA number")
	review.add_argument("--recent", type=int, default=5, help="in a dry run, how many of the newest tickets to review")
	merge = sub.add_parser("merge-post", help="describe the commits in base..head")
	merge.add_argument("--base", required=True)
	merge.add_argument("--head", required=True)
	merge.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", "appdevforall/CodeOnTheGo"))
	args = parser.parse_args()
	if args.command == "ticket-review":
		ticket_review(args.state, args.recent)
	else:
		merge_post(args.base, args.head, args.repo)


if __name__ == "__main__":
	main()
