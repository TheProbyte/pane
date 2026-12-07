# Bloom

A one-thumb Android home screen in retro 70s colors. Built for a Pixel 10 Pro XL.

- A clock, a dot, and up to 5 **quick apps** in a small arc around the dot: tap to open, hold to swap.
- **Hold the dot and drag.**
- 3–5 rings bloom out (you name them). Slide onto one and its 5–7 slots fly out. Once you're past
  the ring names the ring locks, so you can sweep across to any slot. Slide back onto the dot to cancel.
- **Let go on a slot** to open its app. Empty slots ask which app should live there, then remember it.
- **Let go on a ring** to open its first slot.
- **Hold on a filled slot** for a second (a ring fills around it) to swap or clear it.
- **Double-tap the dot** to jump back to the last app you were in.
- **Flick straight up** from the dot to search every app.
- **Home info** (top left, all optional): tap the clock for alarms, the date for your calendar,
  the weather for your weather app; a battery pill; what's playing (only while something plays);
  Dexcom glucose (tap: Dexcom, hold: the last 3 hours with your low and high lines).
- **Swipe down anywhere** for notifications. **Double-tap empty space** to lock.
- **Folders:** any slot can hold a folder; let go on it and tap an app.
- **Swipe up anywhere to search** (or flick up from the dot) — recent apps first, fuzzy matching
  ("yts" finds YT Studio) with your most-used apps on top, plus "timer 10", unit conversions
  ("5 mi in km", "350 f to c"), math, settings, contacts and web. Hold an app in search to select it, tap more, then Hide.
- **Hold anywhere else on the home screen** for Settings: ring and slot counts, quick apps, ring size,
  move the dot anywhere, themed or full-color icons, clock font, backdrop (film grain or your photo,
  with dim, blur, color tone, vignette, grain and photo position applied everywhere the photo shows),
  hide the status bar, ring colors (retro, from your photo, or picked per ring), night mode,
  vibration strength, how apps open (including Glass zoom), animation speed, hidden apps, updates,
  and saving/restoring your whole layout to a file.
- **Swipe right** from home for this month's calendar on frosted glass: dots on days with plans, tap a day for
  what's on, hold one to add something, swipe up/down for other months, swipe left to go back. The glass takes
  a wash of the month's season, today sits in the colour of the hour's light, and days with plans glow faintly.
- **Film grain alone** (Settings → Wallpaper, with Follows the day on): a 70s sunburst behind the clock in your ring
  colours, low at dawn, high and pale at noon, wide and orange at sunset, stars and a moon at night. Its rays turn
  for a few seconds when you come home and while you hold the dot.
- **Holding the dot** gathers a soft light in the colour of the ring your thumb is on.
- **Clock behind the subject:** the photo's subject (found on the phone, once per photo) sits in front of the clock
  wherever they meet. **Weather on the glass:** raindrops that bend the photo when it rains, haze in fog, a warm
  glow at a clear sunset.
- **Edit the look live** (Settings → Wallpaper): a short panel over the real home screen for dim, blur, color,
  grain, vignette, photo position, text shade, clock-behind-subject, weather (with a preview and drop amount,
  size, how often they run, trails, shine, fog, sunset glow) and hold blur. Every change shows instantly.
- **Undo:** removing, swapping, hiding or auto-filling apps shows an Undo pill for a few seconds (flick it away if you don't need it).
- Updates itself from this repo's Releases every few hours.
- Haptic ticks as your thumb crosses each ring and slot.

## Install on your phone

1. On your phone, open **Releases** in this repo and tap the newest `KadeLauncher-0.1.N.apk`.
2. Open the download. The first time, Android asks you to allow installs from your browser: allow it.
3. Press Home and pick **Bloom**, or go to Settings → Apps → Default apps → Home app.

New versions install over the old one and keep your rings and slots.
To go back, set Pixel Launcher as the Home app again.

## How it's built

Plain Kotlin and the Android framework (one library: Google's on-phone subject finder, for the clock behind the subject). The arc is one custom-drawn view
with spring animations (`ArcView.kt`). Every push to `main` builds a signed APK with GitHub Actions
and publishes it as a release. The fonts (Fraunces and Outfit, from Google Fonts) are fetched at build time.
Pushes to any other branch run `screens.yml` instead: a debug build on an emulator, a screenshot of every
screen (artifact `screens`), no secrets and no release. See `CLAUDE.md` for the house rules.

`app/app-signing.keystore` is a shared sideload key so updates install over each other.

### Private signing key

If the repo has these Actions secrets, builds are signed with that private key instead:
`KEYSTORE_B64` (the keystore, base64), `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.
Switching keys means the next build can't install over the old one: save your layout to a file
first (Settings → Backup), uninstall, install the new build, then restore from the file.
