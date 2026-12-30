"""Tests for doc_alerts.py, with Jira, Claude and Slack faked. Run: uv run scripts/test_doc_alerts.py"""

import contextlib
import http.server
import io
import json
import os
import re
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

import doc_alerts as da

TAGS = "idetooltips/src/main/java/org/appdevforall/codeonthego/idetooltips/TooltipTag.kt"

DIFF = f"""diff --git a/db/schema.sql b/db/schema.sql
--- a/db/schema.sql
+++ b/db/schema.sql
@@ -4 +3,0 @@
--- a removed SQL comment, not a file header
diff --git a/app/src/main/java/A.kt b/app/src/main/java/A.kt
--- a/app/src/main/java/A.kt
+++ b/app/src/main/java/A.kt
@@ -9,0 +10,2 @@
+	view.tooltipTag = "project.duplicate"
+	other.tooltipTag = "project.only.literal"
diff --git a/app/src/test/java/ATest.kt b/app/src/test/java/ATest.kt
--- a/app/src/test/java/ATest.kt
+++ b/app/src/test/java/ATest.kt
@@ -1,0 +2 @@
+	FakeItem(tooltipTag = "tag.from.test")
diff --git a/{TAGS} b/{TAGS}
--- a/{TAGS}
+++ b/{TAGS}
@@ -20 +20 @@
-	const val MOVED = "project.moved"
+	const val MOVED = "project.moved"
@@ -40,0 +41 @@
+	const val PROJECT_DUPLICATE = "project.duplicate"
diff --git a/resources/src/main/res/values/strings.xml b/resources/src/main/res/values/strings.xml
--- a/resources/src/main/res/values/strings.xml
+++ b/resources/src/main/res/values/strings.xml
@@ -7 +7 @@
-	<string name="changed">Old</string>
+	<string name="changed">New</string>
@@ -100,0 +101,10 @@
+	<string name="duplicate">Duplicate &amp; copy</string>
+	<string name="long_one">First line
+		second line</string>
+	<plurals name="files">
+		<item quantity="one">%d file</item>
+		<item quantity="other">%d files</item>
+	</plurals>
+	<string-array name="modes">
+		<item>Fast</item>
+	</string-array>
diff --git a/resources/src/main/res/values-de/strings.xml b/resources/src/main/res/values-de/strings.xml
--- a/resources/src/main/res/values-de/strings.xml
+++ b/resources/src/main/res/values-de/strings.xml
@@ -50,0 +51 @@
+	<string name="duplicate">Duplizieren</string>
diff --git a/testing/common/src/main/res/values/strings.xml b/testing/common/src/main/res/values/strings.xml
--- a/testing/common/src/main/res/values/strings.xml
+++ b/testing/common/src/main/res/values/strings.xml
@@ -1,0 +2 @@
+	<string name="fixture">Fixture</string>
"""


class ParseDiffTest(unittest.TestCase):
	def test_line_numbers_come_from_the_hunk_header(self):
		added, _ = da.parse_diff(DIFF)
		self.assertIn(("app/src/main/java/A.kt", 11, '\tother.tooltipTag = "project.only.literal"'), added)

	def test_a_removed_line_that_starts_with_two_dashes_is_not_a_header(self):
		_, removed = da.parse_diff(DIFF)
		self.assertIn(("db/schema.sql", "-- a removed SQL comment, not a file header"), removed)


class NewStringsTest(unittest.TestCase):
	def test_default_language_strings_with_their_lines(self):
		strings = da.new_strings(*da.parse_diff(DIFF))
		path = "resources/src/main/res/values/strings.xml"
		self.assertEqual(
			strings,
			[
				da.NewString("duplicate", path, 101, "Duplicate &amp; copy"),
				da.NewString("long_one", path, 102, "First line second line"),
				da.NewString("files", path, 104, "one: %d file | other: %d files"),
				da.NewString("modes", path, 108, "Fast"),
			],
		)


class NewTooltipTagsTest(unittest.TestCase):
	def test_definition_wins_and_moved_and_test_tags_are_left_out(self):
		tags = da.new_tooltip_tags(*da.parse_diff(DIFF))
		self.assertEqual(
			tags,
			[
				da.TooltipTagFact("PROJECT_DUPLICATE", "project.duplicate", TAGS, 41),
				da.TooltipTagFact(None, "project.only.literal", "app/src/main/java/A.kt", 11),
			],
		)


class JiraKeysTest(unittest.TestCase):
	def test_keys_from_subject_body_and_branch_once_each(self):
		text = "ADFA-3517: Duplicate (#2433)\n\nSee ADFA-40 and ADFA-3517.\nfeature/adfa-7285-doc-alerts"
		self.assertEqual(da.jira_keys(text), ["ADFA-3517", "ADFA-40", "ADFA-7285"])

	def test_pr_number_only_at_the_end_of_the_subject(self):
		self.assertEqual(da.pr_number("ADFA-3517: Duplicate a project (#2433)"), 2433)
		self.assertIsNone(da.pr_number("Revert (#12) partly"))


class SlackTest(unittest.TestCase):
	def test_a_dry_run_fails_on_a_payload_over_slack_limits(self):
		with mock.patch.object(da, "DRY_RUN", True), mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": ""}), contextlib.redirect_stdout(io.StringIO()):
			da.post(da.slack_message("x", [da.section("x")] * 50), "ADFA-1")
			with self.assertRaises(SystemExit):
				da.post(da.slack_message("x", [da.section("x")] * 51), "ADFA-1")
			with self.assertRaises(SystemExit):
				da.post(da.slack_message("x", [da.section("x" * (da.SECTION_CHARS + 1))]), "ADFA-1")

	def test_a_long_list_stays_in_its_block_budget_and_says_what_it_left_out(self):
		blocks = da.list_blocks("Strings", [f"- line {n} " + "x" * 200 for n in range(100)], 2)
		texts = [b["text"]["text"] for b in blocks]
		self.assertEqual(len(blocks), 2)
		self.assertTrue(all(len(t) <= da.SECTION_CHARS for t in texts))
		shown = sum(t.count("- line ") for t in texts)
		self.assertTrue(texts[-1].endswith(f"+{100 - shown} more"))

	def test_mentions_in_model_text_reach_slack_escaped(self):
		verdict = da.Verdict(True, ["user_docs"], "Tell <!here> & @channel")
		issue = {"key": "ADFA-1", "fields": {"summary": "<!channel> summary"}}
		text = da.ticket_payload(issue, verdict)["blocks"][0]["text"]
		self.assertTrue(text["verbatim"])
		self.assertNotIn("<!", text["text"])

	def test_a_resource_name_that_is_not_valid_is_not_a_new_string(self):
		path = "res/values/strings.xml"
		added = [(path, 1, '<string name="<!channel>">x</string>'), (path, 2, '<string name="ok_name.v2">y</string>')]
		self.assertEqual([s.name for s in da.new_strings(added, [])], ["ok_name.v2"])

	def test_a_long_description_full_of_escaped_characters_still_fits_its_block(self):
		facts = da.MergeFacts("c" * 40, "Subject", None, [], [], [])
		payload = da.merge_payload(facts, da.MergeProse(True, "List<String> && " * 400, []), "o/r")
		text = payload["blocks"][1]["text"]["text"]
		self.assertLessEqual(len(text), da.SECTION_CHARS)
		self.assertNotRegex(text, r"&[a-z]*$")
		with mock.patch.object(da, "DRY_RUN", True), mock.patch.object(da, "IN_ACTIONS", True), mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": ""}), contextlib.redirect_stdout(io.StringIO()):
			da.post(payload, "c" * 10)

	def test_a_push_that_creates_the_branch_posts_nothing(self):
		out = io.StringIO()
		with mock.patch.object(da, "git", side_effect=AssertionError("no git call expected")), mock.patch.object(da, "post") as post, contextlib.redirect_stdout(out):
			da.merge_post("0" * 40, "a" * 40, "o/r")
		post.assert_not_called()
		self.assertIn("nothing to post", out.getvalue())

	def test_string_names_are_escaped_and_paths_are_url_encoded(self):
		facts = da.MergeFacts("c" * 40, "Subject", None, [], [da.NewString("a<!channel>", "res/values/my strings.xml", 3, "v")], [])
		text = json.dumps(da.merge_payload(facts, da.MergeProse(False, "", []), "o/r"))
		self.assertNotIn("<!", text)
		self.assertIn("/blob/" + "c" * 40 + "/res/values/my%20strings.xml#L3|", text)


class AdfTextTest(unittest.TestCase):
	def test_paragraphs_breaks_and_mentions(self):
		doc = {
			"type": "doc",
			"content": [
				{"type": "paragraph", "content": [{"type": "text", "text": "One"}, {"type": "hardBreak"}, {"type": "mention", "attrs": {"text": "@Hal"}}]},
				{"type": "paragraph", "content": [{"type": "text", "text": "Two"}]},
			],
		}
		self.assertEqual(da.adf_text(doc), "One\n@Hal\nTwo\n")
		self.assertEqual(da.adf_text(None), "")


SECRET = "Secret summary from Jira"


def answer(**verdict):
	return 200, json.dumps({"stop_reason": "end_turn", "content": [{"type": "text", "text": json.dumps(verdict)}]})


NEEDS_DOCS = answer(needs_docs=True, types=["user_docs"], reason="Secret reason from the model")
NO_DOCS = answer(needs_docs=False, types=[], reason="Secret reason from the model")


class SecretsTest(unittest.TestCase):
	def test_a_malformed_webhook_is_refused_without_printing_it(self):
		for url in ("https://hooks.slack.com/services/T0/B0/TOKEN PART", "https://evil.example/services/T0/B0/TOKEN"):
			with self.subTest(url), mock.patch.dict(os.environ, {"SLACK_WEBHOOK_URL": url}), mock.patch.object(da, "DRY_RUN", False), mock.patch.object(da, "request") as request:
				with self.assertRaises(SystemExit) as e:
					da.post(da.slack_message("x", [da.section("x")]), "ADFA-1")
				self.assertNotIn("TOKEN", str(e.exception))
				request.assert_not_called()

	def test_a_redirect_is_not_followed_and_the_key_stays_home(self):
		received = []

		class Target(http.server.BaseHTTPRequestHandler):
			def do_GET(self):
				received.append(self.headers.get("x-api-key"))
				self.send_response(200)
				self.end_headers()

			def log_message(self, *args):
				pass

		target = http.server.HTTPServer(("127.0.0.1", 0), Target)

		class Redirect(Target):
			def do_POST(self):
				self.send_response(302)
				self.send_header("Location", f"http://127.0.0.1:{target.server_port}/")
				self.end_headers()

		origin = http.server.HTTPServer(("127.0.0.1", 0), Redirect)
		for server in (target, origin):
			threading.Thread(target=server.serve_forever, daemon=True).start()
			self.addCleanup(server.server_close)
			self.addCleanup(server.shutdown)
		status, _ = da.request("POST", f"http://127.0.0.1:{origin.server_port}/", {}, {"x-api-key": "sk-ant-FAKE"}, timeout=5)
		self.assertEqual(status, 302)
		self.assertEqual(received, [])


class TriageCriteriaTest(unittest.TestCase):
	def test_the_criteria_name_every_type_and_hide_the_editor_notes(self):
		criteria = da.triage_criteria()
		for name in da.DOC_TYPES:
			self.assertIn(name, criteria)
		self.assertNotIn("<!--", criteria)
		self.assertNotIn("Notes for editors", criteria)
		self.assertTrue(criteria.startswith("You review new Jira tickets"))


	def test_the_merge_prompt_wraps_the_style_guide_in_the_fixed_rules(self):
		prompt = da.prose_system()
		self.assertNotIn("<!--", prompt)
		self.assertNotIn("Notes for editors", prompt)
		self.assertNotIn("{style}", prompt)
		style = prompt.index("## What counts as user-visible")
		self.assertLess(prompt.index("Return:"), style)
		self.assertLess(style, prompt.index("override the style guide"))


class TicketReviewTest(unittest.TestCase):
	"""ticket_review against fake Jira (ADFA-11 and ADFA-12), Claude (an answer per key) and Slack."""

	def review(self, answers, dry_run=False, in_actions=False):
		self.posted = []
		issues = [{"key": k, "fields": {"summary": f"{SECRET} {k}", "issuetype": {"name": "Task"}}} for k in ("ADFA-12", "ADFA-11")]

		def fake_request(method, url, body=None, headers=None, timeout=60):
			if url.startswith(da.JIRA_BASE):
				return 200, json.dumps({"issues": issues})
			if url == da.ANTHROPIC_URL:
				return answers[re.search(r"Key: (\S+)", body["messages"][0]["content"])[1]]
			self.posted.append(json.dumps(body))
			return 200, "ok"

		env = {"JIRA_EMAIL": "e", "JIRA_API_TOKEN": "t", "ANTHROPIC_API_KEY": "k", "SLACK_WEBHOOK_URL": "https://hooks.slack.com/services/T0/B0/x", "GITHUB_STEP_SUMMARY": str(self.summary)}
		patches = (
			mock.patch.dict(os.environ, env),
			mock.patch.object(da, "request", fake_request),
			mock.patch.object(da, "DRY_RUN", dry_run),
			mock.patch.object(da, "IN_ACTIONS", in_actions),
			mock.patch.object(da.time, "sleep"),
		)
		with contextlib.ExitStack() as stack:
			for p in patches:
				stack.enter_context(p)
			os.environ.pop("DOC_ALERTS_FAKE_MODEL", None)
			self.out = io.StringIO()
			with contextlib.redirect_stdout(self.out), contextlib.redirect_stderr(io.StringIO()):
				da.ticket_review(self.state, 5)

	def setUp(self):
		tmp = tempfile.TemporaryDirectory()
		self.addCleanup(tmp.cleanup)
		self.state = Path(tmp.name, "last-reviewed")
		self.state.write_text("10\n")
		self.summary = Path(tmp.name, "summary.md")
		self.summary.touch()

	def test_a_ticket_the_model_cannot_judge_goes_to_a_person_and_the_run_goes_on(self):
		failures = {
			"refusal": (200, json.dumps({"stop_reason": "refusal", "content": []})),
			"max_tokens": (200, json.dumps({"stop_reason": "max_tokens", "content": []})),
			"schema_enforcement_failed": (200, json.dumps({"stop_reason": "schema_enforcement_failed", "content": []})),
			"types is not a list": answer(needs_docs=True, types="user_docs", reason="x"),
		}
		for reason, failure in failures.items():
			with self.subTest(reason):
				self.state.write_text("10\n")
				self.review({"ADFA-11": failure, "ADFA-12": NEEDS_DOCS})
				self.assertEqual(len(self.posted), 2)
				self.assertIn(f"ADFA-11: automatic review failed ({reason}), review it by hand", self.posted[0])
				self.assertNotIn(SECRET, self.posted[0])
				self.assertIn(f"{SECRET} ADFA-12", self.posted[1])
				self.assertEqual(self.state.read_text(), "12\n")

	def test_a_first_run_with_no_ticket_to_start_from_records_nothing(self):
		self.state.unlink()
		with mock.patch.object(da, "search", return_value=[]), contextlib.redirect_stdout(io.StringIO()):
			da.ticket_review(self.state, 5)
		self.assertFalse(self.state.exists())

	def test_a_service_failure_stops_the_run_before_the_ticket(self):
		with self.assertRaises(SystemExit) as e:
			self.review({"ADFA-11": NO_DOCS, "ADFA-12": (401, "invalid x-api-key")})
		self.assertNotIsInstance(e.exception, da.ModelAnswerError)
		self.assertEqual(self.posted, [])
		self.assertEqual(self.state.read_text(), "11\n")

	def test_a_dry_run_in_actions_logs_no_jira_or_model_text(self):
		self.review({"ADFA-11": NEEDS_DOCS, "ADFA-12": NEEDS_DOCS}, dry_run=True, in_actions=True)
		for shown in (self.out.getvalue(), self.summary.read_text()):
			self.assertIn("ADFA-12", shown)
			self.assertNotIn("Secret", shown)
		self.assertEqual(self.posted, [])

	def test_a_local_dry_run_shows_the_whole_payload(self):
		self.review({"ADFA-11": NEEDS_DOCS, "ADFA-12": NEEDS_DOCS}, dry_run=True)
		self.assertIn(f"{SECRET} ADFA-12", self.out.getvalue())
		self.assertIn("Secret reason from the model", self.summary.read_text())
		self.assertEqual(self.state.read_text(), "10\n")


if __name__ == "__main__":
	unittest.main()
