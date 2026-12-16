# ADFA-6633: find the source of the off-device HTTPS connection

Goal: name the host and the code that opens it, and reproduce it on demand. No fix until both are done.

## Result (2026-12-15): confirmed

The WebView's autofill asks `https://content-autofill.googleapis.com/v1/pages/...` about the form fields on our Help pages. The host name comes from the WebView's own disk cache, not from inference.

Pixel 6 Pro, WebView 158.0.8127.94, CoGo C-d-1213-1711 (includes ADFA-6589). Each run was a fresh process that opened Help from the side menu, then loaded the page over DevTools.

| Run | WebView data | Page after Help's index | Off-device bytes (received / sent) |
|---|---|---|---|
| A2 | cleared | `PdfRenderer.html` (no fields) | Help index 19,642 / 10,351; page 0 |
| B2 | cleared | PDF viewer | Help index 19,470 / 10,631; page 697 / 499 |
| B3 | cleared | PDF viewer | Help index 18,295 / 9,804; page 713 / 853 |
| C1, C2 | kept | PDF viewer (C2 also `PdfRenderer.html`) | 0 |
| D1 | cleared | PDF viewer, phone autofill service off | Help index 19,120 / 10,326; page 651 / 499 |

- **Same event as the ticket:** untagged, main app process, `2001:4860:484x:400::`, and in A2 the identical DNS count (546 in / 194 out).
- **Trigger:** Help's own index page (`i/index.html`, which has a search form) is enough. The PDF viewer adds a second, small request.
- **Why it would not reproduce:** replies are cached on disk for 7 days (`max-age=604800`), so a fresh process sends nothing. This fits the 2026-10-19 rounds; their cache state was not recorded.
- **Not stopped by** ADFA-6589 (present in this build) or by turning off the phone's autofill service.
- **What is sent:** decoded requests hold the WebView version, hashed form and field signatures, and small numeric codes. No page address or typed text was in them.
- **DevTools** reported no off-device request in any run.

A1, B1 and dbg were discarded: the phone's installed `documentation.db` lacks the `templateId` column, so every Help page returned error 500. The valid runs used a newer database as the Download-folder override.

### Steps to reproduce

1. Use a debug build whose Help pages load, on a phone with internet.
2. Force-stop CoGo, then `run-as org.appdevforall.codeonthego rm -rf app_webview cache/WebView`.
3. Open CoGo, open the side menu, tap Help.
4. `run-as org.appdevforall.codeonthego sh -c 'cat cache/WebView/Default/HTTP*/Cache_Data/*_0' | strings | grep content-autofill` shows the request.
5. Repeat without step 2: no traffic.

Not run: the Firebase check (step 5 of the plan). No fix has been chosen.

## Lead hypothesis

**The WebView's built-in autofill asks Google (`content-autofill.googleapis.com`) what the form fields on a documentation page mean.**

| ID | Evidence | Status |
|---|---|---|
| F01 | Both sighted addresses (`2001:4860:4842:400::`, `2001:4860:4840:400::`) are in the 8-address pool that serves many `*.googleapis.com` hosts. `app-measurement.com` (Firebase Analytics) resolves elsewhere. | Checked by DNS 2026-12-15, from the Mac; pools can move |
| F02 | The ticket's DNS exchange, 194 bytes out and 546 in, is one A plus one AAAA query. The 352-byte difference is exactly 8 A + 8 AAAA answers. | Calculated |
| F03 | 194 bytes gives a 31-character host name (DNS over IPv6, no EDNS). `content-autofill.googleapis.com` has 31. Other transports give 20, 40 or 51; no googleapis host in the WebView has those lengths. | Calculated; the transport is assumed |
| F04 | That host name is in the Pixel 6 Pro's WebView (158.0.8127.94), and the phone has Google autofill on. | Checked on the phone; its October WebView version is unknown |
| F05 | Chromium sends the query when a page with form fields is parsed, with no tap needed, from the browser side. DevTools' page view and `shouldInterceptRequest` should not see it, so ADFA-6589 would not stop it. | Request path read in Chromium `main`; the visibility claim is inferred |
| F06 | It would be a native, untagged socket in the app's main process, as sighted. | Inferred |

**What it does not explain yet:** four fresh-process rounds on 2026-10-19 made no connection attempt. Chromium's query cache is in memory, so a fresh process should ask again. Possible reasons: the WebView's on-disk HTTP cache, or a server-controlled feature flag. Step 3 tests the first.

## Other candidates

| ID | Candidate | Standing |
|---|---|---|
| F07 | Firebase Installations | Weak: tags its sockets, and its host name is 36 characters |
| F08 | Firebase Analytics direct upload | Weak: host not in the pool. Its library has an untagged `openConnection`, so step 5 still tests it |
| F09 | Safe Browsing; page content such as YouTube | Ruled out by the ticket: the first sighting's build already blocked both |
| F10 | Gradle re-checking a missing dependency (the 11:09 bytes) | Separate cause, different process; not covered here |

## Steps

Device: Pixel 6 Pro, the phone in the ticket, claimed through `adbfarm` for the whole run. Restore every setting, then release.

1. **Update the tools.** `sockwatch.py` and `uidbytes.sh` take the serial, package and UID as arguments. The app's UID on that phone is now 10404 and the package is `org.appdevforall.codeonthego`.
2. **Turn on the WebView's own network log** (NetLog, through WebView DevTools or a command-line flag; confirm which works on this version). It records full URLs, so it names the host directly, and it does not freeze the app as LLDB did. Check that it works by loading a page that makes a known request.
3. **Reproduce.** Debug build from this branch, telemetry declined. Open one page per fresh process, with a byte count before and after. Between cases, clear only the WebView's data (`app_webview` and its cache).

   | Case | Page | WebView data | Autofill service | Expected if F05 is right |
   |---|---|---|---|---|
   | A (baseline) | no form fields | cleared | on | 0 bytes |
   | B | PDF viewer (has input fields) | cleared | on | query to `content-autofill` |
   | C | PDF viewer again | kept | on | 0 bytes if the disk cache is the reason |
   | D | PDF viewer | cleared | off | shows whether the phone setting matters |

   Repeat B three times. Also run the ticket's full page sets once.
4. **Decide.**
   - B connects, A does not, and NetLog names the host: root cause found. Record the steps and logs.
   - B connects to another host: NetLog names it; follow that host.
   - Nothing connects: retry B on the October build (parent of `8d13092820`) and on an older WebView, then go to step 5.
5. **Test Firebase separately, with no WebView opened.** Decline telemetry, open a project, build, and watch for 30 minutes. Use a build with the real `google-services.json`; the ticket's build had a placeholder, so it never covered this. Then repeat with telemetry accepted, to list what the onboarding answer changes. This answers the question Hal asked on the ticket.
6. **Report.** Post the evidence to the ticket. Choose a fix only then.

## Noted on the way

| ID | Finding |
|---|---|
| F11 | With telemetry declined, opening a project, building, deep links and Quick Build still start Firebase Analytics and log events, with collection switched off (`AnalyticsManager.kt`, the lazy `analytics` field). Step 5 shows whether anything leaves the phone. |
| F12 | The Markdown preview plugin and Termux help WebViews do not use ADFA-6589's blocking. |
