# Documentation alerts

Two GitHub Actions workflows tell the documentation team in Slack `#documentation-request` about work that needs documentation (ADFA-7285). They mention no one. The logic is `scripts/doc_alerts.py`: the script finds every fact, and Claude writes only the prose.

| Workflow | Runs | Posts |
| --- | --- | --- |
| `doc-ticket-review.yml` | every 30 minutes (:07 and :37), and by hand | one message for each new ADFA ticket that needs documentation |
| `doc-merge-post.yml` | on every push to `stage` | one message for the push, unless it adds no strings, no tooltip tags and no user-visible change |

## Ticket review

The job reads ADFA tickets with a key above the watermark that are at least 10 minutes old and have no security level, oldest first, at most 50 a run. The ticket review skips a ticket with a security level, so the text of a restricted ticket never goes to Slack or to the public Actions log. ADFA has no security levels today. The wait lets the author write the description, and keeps the watermark from passing a ticket that the search index does not show yet.

For each ticket, Claude returns `{needs_docs, types, reason}`, where `types` is any of `user_docs`, `release_notes`, `web_marketing` and `internal_dev`. When `needs_docs` is true, the job posts a heads-up: a lead line that says no action is needed and the documentation team can join in early, then the ticket link, the types and the reason. When it is false, the job posts nothing and does not change the ticket.

The documentation team owns the review criteria in [`docs/doc-alerts/ticket-review-criteria.md`](../doc-alerts/ticket-review-criteria.md). The file is plain Markdown: the job sends it to Claude as written, without the editor notes in its `<!-- -->` comment. A pull request that changes it runs the review on the five newest tickets as a dry run. A unit test fails if the file loses one of the four type names.

The watermark, the last reviewed ADFA number, is the file `last-reviewed` on the `doc-alerts-state` branch. The job moves it past a ticket only after that ticket's post succeeds, so no ticket is skipped. Delivery is at least once: the `save` job pushes the watermark after the posts, and if that push fails, the next run posts the same tickets again. The first run finds no watermark: it records the newest ticket and posts nothing.

## Merge post

The script reads the pushed range (`before..after`) and finds:

- Jira keys: every `ADFA-N` in the commit messages and in the pull request's branch name, with each ticket's summary from Jira.
- New strings: `<string>`, `<plurals>` and `<string-array>` with a valid resource name, added to a `res/values/*.xml`, with file and line. Translations (`values-xx/`), tests and fixtures are left out, and so is a name that the push also removes, because that string moved or changed.
- New tooltip tags: `const val` lines added to `TooltipTag.kt`, and `tooltipTag = "..."` literals added elsewhere, with file and line.

Claude gets these facts, the list of changed files and the diff without tests and translations, cut at 150,000 characters. It returns whether users see a change, a description in ASD-STE100 Simplified Technical English, and Tier 1 and Tier 2 text for each new tooltip tag. The documentation team owns the writing guidance (what counts as user-visible, the description, the Tier 1 and Tier 2 lengths, and the ASD-STE100 rules) in [`docs/doc-alerts/merge-post-style.md`](../doc-alerts/merge-post-style.md). The script puts that file inside `PROSE_CONTRACT`, whose fixed rules (plain text, only the facts, the exact string labels) override it, because the Slack message depends on them. The message shows the tooltips as a monospace table, because no Slack document says that an incoming webhook takes a `table` block.

## Models

- Ticket review: `claude-haiku-5-5` at low effort. It is a yes-or-no classification of a short ticket. At $0.10 per million input tokens it is the cheapest current model ([Claude pricing](https://platform.claude.com/docs/en/about-claude/pricing)).
- Merge post: `claude-opus-5-6` at medium effort. It reads a large diff and writes text that people publish, and the pricing page says to "start with Claude Opus 5.6 for most workloads". Opus 5.6 costs $4 per million input tokens and $20 per million output tokens. The largest diff, 150,000 characters, is about 40,000 tokens (an estimate), so the largest push costs about $0.16 for input plus at most $0.32 for its 16,000 output tokens.

## Secrets

| Secret | Use |
| --- | --- |
| `CLAUDE_ADFA7285_KEY` | Anthropic API key |
| `DOCREQ_ADFA7285_WEBHOOK` | Slack incoming webhook for `#documentation-request` |
| `JIRA_EMAIL`, `JIRA_API_TOKEN` | Jira, as in `debug.yml` and `stale-experiments.yml` |

Pull request dry runs do not get the webhook, because they never post. The script posts only to a `https://hooks.slack.com/services/` URL, and its error names the variable without its value. It does not follow HTTP redirects, because `urllib` would send the API key and the Jira credentials to the new host. Both workflows pin `actions/checkout` and `astral-sh/setup-uv` by SHA, because they run in the jobs that hold the secrets. With `version: latest-known` and `require-checksums: true`, setup-uv installs the newest `uv` whose checksum is bundled in the pinned setup-uv commit, and checks the download against that checksum. A checksum from uv's own release manifest would come from the same source as the download, so it would not catch a tampered release. To move to a newer `uv`, move the setup-uv pin to a newer commit.

## Failures

A failed Jira, Claude or Slack call fails the job, and no partial message goes out. Ticket review then keeps the watermark at the last ticket that succeeded, and the next run tries the failed ticket again. A failed merge post is not retried: run the job again from the Actions tab.

When Claude gives no usable answer for one ticket (a refusal, an answer cut at `max_tokens`, an answer that does not match the schema after 4 attempts, or an answer the script cannot read), ticket review does not try that ticket again, so one ticket cannot hold up the others. It posts `ADFA-N: automatic review failed (<reason>), review it by hand`, moves the watermark past the ticket and goes on to the next. The message holds only the key and the reason, no ticket text. Merge post has no queue to hold up, so it fails the job for these too.

## Dry run

A pull request that changes either workflow or the script runs both as dry runs with the real secrets: the unit tests, the 5 newest tickets, and the fixed ADFA-3517 merge `a63d9c5a38`. Nothing goes to Slack, and the watermark is not read or written. The job log and summary are public, like this repository, so in GitHub Actions the script shows no Jira text and no text from Claude. It shows ticket keys, verdicts (`needs_docs`, `types`, `user_visible`), counts of Jira keys, strings and tooltip tags, and the block count and size of each payload that it builds but does not post. Every run, dry or not, fails on a payload over Slack's limits (50 blocks, 3,000 characters for a section, 150 for the header).

Locally, `DOC_ALERTS_DRY_RUN=1` prints the whole payload instead of posting it. `DOC_ALERTS_FAKE_MODEL` replaces every Claude answer with the JSON it holds, so no API key is needed:

```bash
export JIRA_EMAIL=... JIRA_API_TOKEN=... DOC_ALERTS_DRY_RUN=1
DOC_ALERTS_FAKE_MODEL='{"user_visible": true, "description": "x", "tooltips": []}' \
	uv run scripts/doc_alerts.py merge-post --base a63d9c5a38^ --head a63d9c5a38
DOC_ALERTS_FAKE_MODEL='{"needs_docs": true, "types": ["user_docs"], "reason": "x"}' \
	uv run scripts/doc_alerts.py ticket-review --state /tmp/unused --recent 3
uv run scripts/test_doc_alerts.py
```

## Why GitHub Actions

The ticket asked for automatic review, so an on-demand Claude skill does not fit. Jira Automation would need a GitHub token stored in Jira and cannot catch up after a missed run; the watermark can. `claude-code-action` does not run on push, and the script already collects the facts, so the model needs no tools: one Messages API call for each ticket or push is enough.
