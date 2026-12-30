"""Tests for the pure parts of doc_alerts.py. Run: uv run scripts/test_doc_alerts.py"""

import json
import unittest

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


if __name__ == "__main__":
	unittest.main()
