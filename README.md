# TokBlok

An Android app for parents: it blocks the endless short-video feeds inside apps on a child's phone **without blocking the apps themselves**. Your child keeps YouTube, Instagram and Snapchat for the useful parts; Shorts, Reels and Spotlight are closed as soon as they are opened, and changing that needs a parent PIN.

TokBlok is a fork of **[Sin Shorts](https://github.com/eliseord/sin-shorts)** by eliseord, which does the detecting and blocking. Sin Shorts is a self-control tool: the person using the phone can pause it after a 30-second wait. This fork turns it into a parental control by putting a PIN in front of everything that loosens the block. If you want the self-control version, use the original.

## What it blocks

| App | What gets blocked | What keeps working |
|---|---|---|
| YouTube | The Shorts tab and any Short that is opened | Regular videos, subscriptions, search |
| Instagram | The Reels tab and the Reels viewer | Feed, stories, messages, profiles |
| Instagram: following only | Covers the home feed (endless suggestions) and locks scrolling on the home screen; one button opens the “Following” feed | “Following” feed, stories, messages, notifications, posting |
| Instagram: Explore | Covers the Explore grid | Searching for people |
| Facebook *(experimental)* | The Reels tab | Everything else |
| Snapchat | Spotlight | Chats, camera, stories, map |
| Snapchat: Discover stories | Stories from creators and publishers, closed as they open | Friends’ stories |
| Snapchat: whole Stories tab *(off by default)* | The Stories tab | Chat, camera, map; friends’ stories opened from Chat |
| Snapchat: cover Discover *(off by default)* | Covers the Discover grid on the Stories tab | The friends’ stories row above it |
| Browsers (Chrome, Firefox, Brave, Edge, DuckDuckGo) | youtube.com/shorts, Shorts opened from Google search, Instagram Reels and TikTok on the web | The rest of the web |
| TikTok *(off by default)* | The whole app | — |

When one of those sections is opened, the app presses Back. If the other app insists, it goes to the home screen.

## What this fork adds to Sin Shorts

- **Parent PIN.** Pausing, switching a category off, allowing shared videos, custom rules and diagnostic mode all ask for the PIN. The PIN replaces Sin Shorts' 30-second wait. Wrong tries lock the prompt for a growing time, up to an hour.
- **Locked from the first start.** Until you choose a PIN, and again if the app's data is cleared, the PIN is the default `8675309`. Change it straight away under **Parent lock → Change PIN**.
- **Snapchat Spotlight and Shorts from Google search** are blocked (both offered back to Sin Shorts).
- **Updates install in place.** Every build is signed with the same key and published under [Releases](https://github.com/mhollander/parent-scroll-blocker/releases).
- New name and icon.

Like the original, the app has no Internet permission, so it cannot send anything off the phone. It only reads the screen structure of the listed apps to recognise those sections.

## Limitations: how it can be got around

TokBlok raises the effort needed to reach these feeds. It is not tamper-proof, and a determined child with time alone with the phone can get past it. Know these before relying on it:

- **Turning off the accessibility service.** Blocking runs as an Android accessibility service, and anyone can switch it off in Settings → Accessibility. The app cannot prevent this. Its main screen shows “Protection needs to be turned on” when that has happened.
- **Uninstalling the app**, or force-stopping it, which usually switches the service off too.
- **Clearing the app's data.** This usually switches the service off, puts the settings back to their defaults and brings back the default PIN.
- **The default PIN is public.** It is written above and in the source code. It only helps against someone who hasn't looked.
- **Sending themselves a link.** “Allow videos people send you” is off by default and needs the PIN to switch on. If you switch it on, one Short, Reel or TikTok opened from a chat or another app can be watched; swiping to the next one is blocked.
- **Snapchat publishers already subscribed to.** Discover stories are recognised by their Subscribe button. A publisher your child already subscribes to may not show one, and then its stories are not closed. Switching on “Snapchat: whole Stories tab” closes that gap.
- **Apps and browsers that aren't on the list.** Other browsers (Samsung Internet, Opera and so on), short video inside other apps, and any app not in the table are not covered. You can add rules yourself, see below.
- **App updates.** YouTube, Instagram and the rest change their internals from time to time. When that happens a section stops being blocked, with no warning, until a rule is updated.
- **Diagnostic mode left on.** Custom rules and diagnostics lock again when you leave the app. While diagnostic mode is on they stay open for up to ten minutes instead, because capturing needs a trip to another app and back. Turn diagnostic mode off, or tap “Lock custom rules and diagnostics now”, before handing the phone back.
- **Android itself.** Battery saving can stop the service on some phones (the setup guide asks Android not to), and booting in safe mode disables all installed apps.
- **Another device or account.** It only covers the phone it is installed on.

What helps: use it alongside Google Family Link or similar rather than instead of it, keep the PIN to yourself, and open the app now and then. The status at the top should say “Protection active”, and “Blocked today” shows whether it is doing anything.

## Install

1. On the child's phone, download [`ParentScrollBlocker.apk`](https://github.com/mhollander/parent-scroll-blocker/releases/latest/download/ParentScrollBlocker.apk).
2. Play Protect blocks accessibility apps downloaded from a browser or file manager. To install: Play Store → profile picture → Play Protect → ⚙️ → turn off “Scan apps with Play Protect”, install the APK, and **turn it back on**. Alternatively, run `adb install ParentScrollBlocker.apk` from a computer.
3. Open **TokBlok**. A step-by-step guide:
   - takes you to the accessibility switch and detects when it is on;
   - if Android shows “App was denied access” or “Restricted setting”, explains how to unlock it and opens the right screen;
   - optionally asks Android not to stop the app to save battery;
   - lets you choose what to block (switching something off needs the PIN);
   - opens a test Short and checks that it gets closed.
4. Go to **Parent lock → Change PIN**, enter the default `8675309`, and choose your own PIN of 6 to 12 digits.

If you have the original Sin Shorts installed, uninstall it: the two are separate apps and would both run.

Later versions install over the old one from the same link, keeping the settings and the PIN.

**Forgotten PIN:** clear the app's data in Android settings (Apps → TokBlok → Storage). The PIN goes back to the default, and the setup guide has to be done again.

## If an app updates and stops being blocked

1. In TokBlok, unlock and turn on **Diagnostic mode**.
2. Open the section you want blocked (for example, the Reels tab) and come back to TokBlok.
3. Find an ID that only appears in that section and add a rule under **Custom rules**. Check that the rest of the app still works.

Rule format, one per line:

```
package[,package2] | type:value
```

| Type | Meaning |
|---|---|
| `id:NAME` | a visible view has that ID |
| `idsel:NAME` | that view is selected (active tab) |
| `idany:NAME` | a view with that ID is visible, whatever its size (`id` ignores views narrower than most of the screen) |
| `text:TEXT` | a visible view’s text or description contains TEXT |
| `textsel:TEXT` | same, but selected |
| `url:TEXT` | the browser address bar contains TEXT |
| `webid:ID@SITE` | a web page of SITE shows an element with that HTML id (for players the address bar doesn’t reveal) |
| `app` | blocks the whole app |

Example: `com.snapchat.android | id:spotlight_container`

The built-in rules live in `app/src/main/java/io/github/sinshorts/Rules.java`.

## Build

Builds are made by the `Family build` workflow in `.github/workflows/family-build.yml`. Every push to `main` is signed with the key held in the repository's secrets (`KEYSTORE_B64`, `KS_PASS`) and published as a release.

The workflow keeps Sin Shorts' source files as they are, so that its updates merge cleanly, and applies three things while building: the name TokBlok, the app ID `io.github.mhollander.tokblok`, and a version number that rises with every build. That is why the source still says “Sin Shorts” and uses the `io.github.sinshorts` package.

To build your own copy, fork the repository, add your own keystore to those two secrets, and update the certificate fingerprint at the top of the workflow. Running `./build.sh` directly gives an unrenamed Sin Shorts build with the fork's features.

## Structure

```
app/src/main/java/io/github/sinshorts/
  BlockerService.java      accessibility service: detects and exits      (Sin Shorts)
  Rules.java               built-in rules and rule format                (Sin Shorts)
  Curtain.java             overlay over Instagram's feed                 (Sin Shorts)
  MainActivity.java        settings screen                               (Sin Shorts)
  OnboardingActivity.java  setup guide                                   (Sin Shorts)
  ParentLock.java          the PIN: storage, prompts, locked cards       (this fork)
  ParentLockActivity.java  PIN prompt before pausing or loosening        (this fork)
  FamilyApp.java           fork defaults; locks the cards on leaving     (this fork)
  WebIds.java              the webid rule type                           (this fork)
  Nodes.java               the idany rule type                           (this fork)
  SnapCurtain.java         where the Snapchat Discover curtain goes      (this fork)
tools/make_family_icon.py  generates the icon                            (this fork)
```

The technical dossier in [`docs/`](docs/) is the original project's and describes Sin Shorts.

## Credit and licence

All of the detection and blocking is the work of [eliseord](https://github.com/eliseord/sin-shorts). MIT licence, same as the original.
