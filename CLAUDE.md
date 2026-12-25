# Pane: house rules

Pane (once Bloom) is a personal launcher for one person on one Android phone (Pixel, Android 13+), sideloaded; family
may run it too. It lives in TheProbyte/pane (package `tv.latentdiffusion.launcher`). Vault, Notes, Crate and Chime are its siblings and
took their look from it. It is the phone's home screen: it must never crash and never get slower.

## Build

- `.github/workflows/build.yml` builds only on pushes to `main`, and every run of it (started by hand too) publishes
  a release the phone installs by itself. Never start it by hand; never push to `main` to try something.
- Pushes to any other branch run `screens.yml`: a debug build on an emulator, a screenshot of every screen over a
  drawn photo (job `screens`, artifact `screens`, plus `crashes.txt`, `log.txt`, `frames.txt`). No secrets, no
  release. A second small job puts shrunken pictures on the `shots` branch (one commit, replaced every run): `git fetch
  origin shots` to look at them. GitHub's own actions only, pinned to commit SHAs (keep the `# vX` comment).
- The hooks that drive it live only in `app/src/debug` (`DebugHooks`); release builds get the no-op in
  `app/src/release`. Add new screens to `.github/screens.sh`. The emulator has no graphics card: `HomeBackdrop.soft`
  leaves out live full-screen blurs and text halos (`setShadowLayer`) there (they stop it), and the last shots run with
  animations off. A commit message line `shots: home widgets` takes only those.
- Signing: the committed keystore and Gradle's signing stay exactly as they are.
- Local check (if an Android SDK is around): `./gradlew compileDebugKotlin compileReleaseKotlin`.

## Code

- Plain Kotlin, one module, no Compose, no XML layouts. One dependency (ML Kit subject segmentation, for the clock
  behind the photo's subject). Nothing else without asking.
- Custom Views drawn on Canvas. Paints, RectFs, Paths and shaders are made once and reused; nothing is allocated
  per frame on home. Still things are drawn once into a RenderNode or bitmap. Redraw only while something moves.
- Motion is `Motion`'s named springs (`Motion.glide`, `enter`, `squeeze`, `run`), never new constants or timed
  animators; they follow Pane's Animation speed and the phone's animation scale (0: land at once).
- Panels are `Glass` (WELL sunk in, PANEL, FLOAT on top; `Glass.over` frosts the photo when there is one);
  buttons are `Lens` (`Lens.main`: mustard, for the one main action); presses are `Press`.
- Text lives inline, short, warm and plain: sentence case, no exclamation marks, numbers as digits; numbers that
  change in place use tabular figures. No phone dialogs: say it on the undo pill (`undoPill.say`), and ask on
  `Ask`'s glass card.
- Commits: small, one change each, message says what changed for the person using it.

## Where things are

| File | What it does |
|---|---|
| `MainActivity.kt` | The one activity: home, and everything laid over it |
| `ArcView.kt` | Home on one canvas: the dot, rings blooming under the thumb (`drawSpot`: the light in the ring's colour), the clock, the backdrop while it isn't the system wallpaper |
| `Sunburst.kt` | Grain alone: the sun, rays, stars and moon by the hour (`Night.sunTimes`), recorded once a minute; rays turn only on arriving home and while the dot is held |
| `HomePieces.kt`, `PieceData.kt`, `PieceEditor.kt`, `Glance.kt`, `Glucose.kt` | What home says: clock, date, weather, battery, glucose |
| `CalendarPage.kt` | Swipe right: the month on frost, the season's wash, today in the hour's light, plans glowing |
| `SetupView.kt`, `LookEditor.kt`, `Controls.kt` | Settings (hub tiles, pages, `Switch`), the live look editor, pills, sliders, swatches |
| `Ask.kt` | The glass card for asking, picking and typing (`show`, `pick`, `field`) |
| `Profiles.kt`, `Veil.kt` | Whole homes to switch between (settings that match `MINE`, kept per profile), by hand or by time; home as it was melting into home as it is |
| `Photos.kt`, `Backup.kt` | Photos kept with room to place them; the backup zip (settings, every photo, icons, drawings, profiles; older .json ones still read) |
| `PlanWords.kt`, `Plans.kt` | "dinner friday 7pm", "note buy milk", "text sam running late" read into plans, notes and people (no Android in `PlanWords`); adding to the phone's calendar with Undo |
| `People.kt`, `NotesLink.kt`, `ChimeLink.kt`, `BugTile.kt` | Contacts for search; handing things to Notes; Chime's timers; glucose from Bug Tile, so only one app signs in to Dexcom |
| `ScratchPad.kt`, `Doodles.kt` | Swipe left: the pad; drawings pinned to home |
| `Dots.kt`, `Services.kt` | Which apps have a notification waiting (the package only, never its words); the services behind that, music and the shade |
| `WeatherArt.kt` | The drawn skies on the weather card |
| `PickerSheet.kt`, `IconMenu.kt`, `HomeMenu.kt`, `WidgetBar.kt`, `WidgetLayer.kt`, `Tour.kt` | Search and pickers, menus, widgets, the first tour |
| `Theme.kt`, `Glass.kt`, `GlassDrawable.kt`, `Motion.kt`, `Spring.kt`, `UndoPill.kt` | The house kit: palette (`Retro`), fonts, glass, lens, springs, the undo pill |
| `Extras.kt`, `WeatherGlass.kt`, `Subject.kt`, `HomeWallpaper.kt`, `Blur.kt` | The backdrop's look (`HomeBackdrop`), night mode, rain on the glass, the photo's subject |
| `Store.kt`, `Apps.kt`, `Updater.kt`, `VaultUpdates.kt` | Settings, the apps, updates from Releases |

## Kotlin traps

- In a class with `init {}`, properties declared below the block are still null/0 while it runs. Declare above.
- `ViewPropertyAnimator` keeps `startDelay`: always `setStartDelay(0)`. A replaced animation never runs `withEndAction`
  (`Motion.glide` cancels both itself).
