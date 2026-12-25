# Pane

A home screen made of glass, for one thumb. It replaces your phone's launcher: your photo, a clock, and one round
dot by your thumb that opens everything. Made for a Pixel 10 Pro XL; it runs on any phone with Android 13 or newer.

## Install

1. On your phone, open [the newest release](https://github.com/TheProbyte/pane/releases/latest) and tap `Pane-0.1.N.apk`.
2. Open the download. The first time, Android asks you to allow installs from your browser: allow it.
3. Press Home and pick **Pane**. (Or Settings, Apps, Default apps, Home app.)

It walks you through the rest, and keeps itself up to date from this page. To go back, set your old launcher as the
Home app again.

## Getting around

| Do this | And |
|---|---|
| Hold the dot, slide out | Rings bloom out; slide onto an app and let go to open it. An empty spot asks what should live there |
| Double-tap the dot | Back to the last app |
| Swipe up | Search |
| Swipe right | Your calendar |
| Swipe left | A blank page to draw or type on (kept in Notes, if you have it) |
| Swipe down | Notifications |
| Double-tap an empty spot | Lock the phone (turn it on in Settings) |
| Hold an empty spot | The menu: next photo, photo sets, profiles, the look, widgets, moving the dot, Settings |
| Hold an app | Its own shortcuts, swap it, change its icon, uninstall |
| Hold the weather, battery, music or glucose | A closer look |

## What's in it

- **Rings:** 3 to 5 of them, named by you, 5 to 7 apps or folders on each, and up to 5 quick apps round the dot.
- **Widgets:** clocks, the date, weather, battery, steps, your next event, music, a verse, your own words and
  drawings, and any app's own widget in a glass frame. Drag, size, join and turn them; ready-made layouts to start from.
- **Your photos:** one, or sets of up to 20 that take turns, each placed and with its own look: dim, blur, color,
  grain. The clock can sit behind the photo's subject, and rain runs down the glass when it rains. Or no photo:
  a 70s sunburst that follows the sun.
- **Profiles:** whole homes to switch between, by hand or by time of day.
- **Search that does things:** apps ("yts" finds YT Studio), people (with Call and Text), settings, and
  `25% of 80`, `5 mi in km`, `timer 10`, `note buy milk`, `dinner friday 7pm`, `text sam running late`.
- **The calendar:** the month on frosted glass. Tap a day for its plans, pinch out to fill the page, hold a plan to
  count down to it on home, and add one the way you'd say it.
- **Dots** on apps with a notification waiting (Pane looks at which app, not at what it says).
- **Glucose** from Dexcom Share, or from Bug Tile: the last 3, 6 or 24 hours. For glancing only.
- **Undo** for nearly everything, and a backup file that holds all of it, photos too.

## What it keeps to itself

Everything stays on the phone. Pane goes online only for its updates (this page), the weather (Open-Meteo, with a
rough location), the verse, the icons of websites you add, and Dexcom if you turn it on. Notes, plans and
messages go to those apps on your phone. Google's subject finder works on the phone too; like the rest of its
kind it tells Google how it's performing, never what's in your photos.

## How it's built

Plain Kotlin and the Android framework, drawn on Canvas, with one library (Google's on-phone subject finder, for the
clock behind the subject). Every push to `main` builds a signed APK with GitHub Actions and publishes it as a
release. Pushes to any other branch run `screens.yml`: a debug build on an emulator and a picture of every screen, kept
on the `shots` branch, with no release. `CLAUDE.md` has the house rules.

`app/app-signing.keystore` is a shared sideload key so updates install over each other. If the repo has these
Actions secrets, builds are signed with that private key instead: `KEYSTORE_B64` (the keystore, base64),
`KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. A build with a new key can't install over the old one: save a backup
first (Settings, Updates & backup), uninstall, install the new build, then restore from the file.
