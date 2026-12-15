# Material 3 Expressive in Vcam (ROADMAP Faz 15)

Design brief and decision record. Read it before touching any layout, style or theme.

## Platform truth

- Views + viewBinding, **Material Components for Android 1.14.0** (stable, `gradle/libs.versions.toml`). No Compose. Compose APIs are never used; a Compose move is a separate project.
- Verified in the 1.14.0 AAR (classes + `res/values`): `Theme.Material3Expressive.*` (Dark, Light, DayNight, DynamicColors, NoActionBar), `Widget.Material3Expressive.*` (Button, IconButton Filled/Tonal/Outlined/Standard, MaterialButtonGroup (+Connected), MaterialButtonToggleGroup, Slider Xsmall..Xlarge, Linear/Circular progress (+Wavy), FAB, AppBar/CollapsingToolbar, Toolbar, NavigationRail, SearchBar), `SizeOverlay.Material3Expressive.Button.IconButton.{Xsmall,Small,Medium,Large,Xlarge}[.Narrow|.Wide][.Square]`, `Motion.Material3.Spring.Expressive.*`, `MaterialAlertDialog.Material3Expressive`, classes `LoadingIndicator` (extends `View`), `MaterialButtonGroup`, `MaterialSplitButton`, `FloatingToolbarLayout`, `MaterialShapes`, `MaterialSwitch`. Public attrs: `shapeAppearanceCorner{Large,ExtraLarge}Increased`, `textAppearance*Emphasized`, `motionSpring{Fast,Default,Slow}{Spatial,Effects}`, `colorSurfaceContainer*`.
- The Expressive theme sets `materialButtonStyle`, `materialIconButton*Style`, `materialButtonGroupStyle`, `appBarLayoutStyle`, `collapsingToolbarLayout*Style`, FAB styles, progress styles, `sliderStyle`, `materialAlertDialogTheme`, `dynamicColorThemeOverlay` (the Expressive dynamic overlay, so `DynamicColors.applyToActivitiesIfAvailable` in `App` picks it up by itself) and the spring motion attrs.
- `LoadingIndicator`, wavy progress and shape morphing on checkable buttons exist in 1.14.0; **device behaviour is verified only from screenshots on the S25 Ultra** (see "Verification").

## Reference: Pixel Camera (Material 3 Expressive)

Verified, 9to5Google 2025-10-16 (Pixel Camera 10.1, first on Pixel 10 as 10.0):
- Viewfinder: shutter is a solid circle with a transparent ring; the two buttons next to it are rounded squares; the last-photo preview has a photo-booth style animation; fewer icons use Dynamic Color; zoom shortcut text is larger.
- Photo Settings sheet: inactive controls are rounded squares, the selected one is a circle; the General/Pro top tabs get the same treatment; "More settings" moved to an ellipsis at the top right (shorter sheet, one-handed reach).
- Camera settings page: Material 3 Expressive containers group related preferences, new switch style; the old "Advanced" menu was merged into one list.

Unverified (third-party only): Pixel 11 / Camera 11.0 (new icon, Magic Capture, Camera Looks, quick access dials, zoom buttons above the shutter that turn into a slider on swipe). Do not claim these as Pixel behaviour.

## Decisions

| Area | Decision | Reason |
| :--- | :--- | :--- |
| Theme | `Theme.Camera` -> `Theme.Material3Expressive.Dark.NoActionBar`; `Theme.App` -> `...DayNight.NoActionBar`; `Theme.Viewer` -> `...DayNight` | Camera chrome stays dark over a live image; settings follow the system. Dynamic color on Android 12+ through the existing `App` call |
| Fallback | Android 10/11 get the Material baseline palette | Dynamic color needs API 31; the device is API 37 |
| Accent | `colorPrimary*` only for state (selected toggle, switch on, recording); neutral surfaces `colorSurfaceContainer*` for chrome | Restraint: accent marks state, not decoration |
| Shape | Rounded squares (`ShapeAppearance.Vcam.Square`, 30%) for side buttons and thumbnail; circle when selected or pressed; 28dp sheet/container corners | Pixel 10.1 vocabulary, shape = role/state |
| Type | Sentence-case mode names; `textAppearance*` roles, `Emphasized` only for primary labels, never for the selected mode (a wider selected tab makes `BottomTabLayout` drop the mode switch, v1.34.0 bug); sp, never dp, so text scales | Scannable, accessibility |
| Motion | Springs (`motionSpring*`) for shape, scale and sheet movement; no animation is the only carrier of state; `ValueAnimator.areAnimatorsEnabled()` / system animator scale respected | Reduced-motion fallback |
| Layout | Geometry the code reads (`threeButtons`, `camera_mode_tabs` height/margins, `repositionTabLayout`) is kept; styling changes inside it | The preview/tab maths in `MainActivity` depends on it |
| IDs | No view id is removed or retyped to an incompatible class | viewBinding + Kotlin keep compiling; verified with `git diff` + grep |

## Component map

| Screen | Before | After |
| :--- | :--- | :--- |
| Shutter | white ring + grey/blue disc | solid white circle, translucent white ring; red dot in video, morphs to rounded stop square while recording |
| Flip / gallery | outlined circles | tonal rounded squares; thumbnail rounded square |
| Mode strip | all-caps text, primary pill | sentence case, secondary-container pill marks the selected mode |
| Settings chevron | surface pill | surface-container pill |
| Recording timer | red pill | dark pill with a red dot |
| Loader | grey ring | `LoadingIndicator` |
| Quick settings | circle icons, plain list | `MaterialButton` tonal icon toggles (square -> circle when checked), 28dp container, switches |
| More settings | flat list | AppBar + grouped containers + switches with icons |
| Gallery / player / dialogs | default | Expressive toolbar/buttons, Expressive alert dialog |

## Accessibility and states

Every control keeps its `contentDescription` / state text (`setFlipCameraIcon`, `setCaptureButtonIcon`, `setThirdCircleIcon` keep their contracts). Touch targets stay >= 48dp. Text is sp. State is never colour-only (selected toggles also change shape and icon). Contrast is checked on the device against the resolved dynamic palette (screenshots), not on source colours.

## Verification

1. `bash tools/resvalidate/check_res.sh` (aapt2 over app + dependency resources; setup in the script header) after every resource edit.
2. `git diff` for removed/retyped view ids, grep the Kotlin for each.
3. CI (`gh run watch`), then the release APK on the S25 Ultra and `screencap` of each screen (`su -c`). Anything not seen on screen is reported as not verified.

## 15.3 and 15.4 (v1.35.0)

- **Segmented list:** `ui/SettingsGroup.kt` > `ListItemLayout` > `ListItemCardView` (`Widget.Vcam.SettingsRow`, `.Panel` for 56dp rows). `SettingsGroup` calls `updateAppearance(index, count)` for the visible rows on every measure, so hiding a row moves the outer corners. The card duplicates its parent's state: a row's click listener goes on the `ListItemLayout`, never on the card.
- **Panel toggles:** `Widget.Vcam.PanelToggle`, the `IconButton.Medium.Square` size overlay. The square → circle morph is built in (`containerShapeChecked`). Flash and grid have more than two states: `toggleCheckedStateOnClick="false"`, and `SettingsDialog` sets icon and `isChecked` (on = not "off").
- **Surfaces:** panel and page `colorSurfaceContainer`, rows `colorSurfaceBright`. Accent color only marks a state that is on.
- **Panel switches:** the switch is the whole row and its text is the label, so TalkBack reads one control per row.
- **App bar:** `collapsingToolbarLayoutMediumStyle`, the toolbar keeps its id `app_bar`.
- `SettingsDialog.resize()` caps the panel at 5/4 of its width or the preview height, whichever is smaller.

## 15.7 Liquid Glass (v1.36.0)

- Opt-in look on top of M3E, not a theme. `ViewfinderGlass` swaps drawables and colors when it is created and gives them back in `remove()`; layouts stay M3E.
- The viewfinder is a `SurfaceView` layer below the window: `RenderEffect` and window blur cannot refract it, so each pane samples a 1/6 size `PixelCopy`. Log tag `ViewfinderGlass` prints the first copy's time.
- `Pane` maps the copy into its host with `View.transformMatrixToGlobal`, so rotated buttons and the panel's own window need no special case.
- Panel tint alpha 166 plus darker rows keeps white text above 4.5:1 over a white scene. Lower it only after checking that again.
