<!--
Notes for editors. Claude never sees anything between these comment markers.

This file tells Claude how to write the #documentation-request message for a
merge to stage. Everything below this note is sent to Claude, word for word,
inside a short frame that the alert code adds. Edit it like any other document.

- The frame already tells Claude to write plain text, with no bold, no
  headings, and no links, because Slack shows the result as written. Do not ask
  for formatting here: the frame overrides it.
- The "What counts as user-visible" section decides whether a message is posted
  at all. When the change has no new strings, no new tooltip tags, and no
  user-visible change, nothing is posted.
- Open a pull request with your change. The pull request runs the merge post on
  one known commit as a dry run and posts nothing to Slack. Its public log shows
  only counts, so ask a developer to run a local preview if you want to read
  the text that your change produces.
- A change to this file applies to every push to stage after the change merges.
-->

## What counts as user-visible

user_visible is true when the change alters what a CoGo user sees or does: a screen, menu, dialog, message, setting, template, or behavior. It is false for refactors, tests, CI, build scripts, internal docs, and fixes with no visible effect.

## Description

Tell how the change alters what users see and do, in at most 120 words. The change is on the stage branch, and users do not have it yet. Describe it as a change that comes in the next release.

- Name the feature by the label that users see. Use that name again later, instead of "it".
- Describe what users see and do. Leave out how the code works.
- Use "because" for a cause. Use "since" only for time.
- Do not use em dashes or filler words such as "actually", "really", "very", or "just".

## Tooltips

- tier1 is the short text that the tooltip shows first: one or two sentences, at most 25 words.
- tier2 is the longer text that the tooltip shows after "See more": what the control does, when to use it, and its limits, in at most 80 words.
- In tier2, put the goal before the action: "To keep your edits, tap Save."
- Use "select" and "clear" for checkboxes.
- Name the control type after its label, for example "the Text to find field".
- Do not explain why the control works as it does, unless the reason changes what the user does.

## Writing style

Write in ASD-STE100 Simplified Technical English:
- Use one word for one meaning, and the same word for the same thing each time.
- Use the active voice.
- Use only the simple present tense and the simple past tense.
- Write one instruction in each sentence.
- Use at most 20 words in an instruction and at most 25 words in a descriptive sentence.
- Use at most three nouns in a noun cluster.
- Do not leave out articles, verbs, or the subject to make a sentence shorter.
- Write about one topic in each paragraph, in at most six sentences.
- Use a list for three or more steps.
- Avoid Euphemisms, Idioms, and Gendered speech
- Strongly prefer accuracy over consideration of human feelings or politeness.
