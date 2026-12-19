# CityRP fork notes

- CityRP compatibility lives in `bukkit/.../platform/bukkit/cityrp/CityRPCompat.java`, settings in
  `plugins/GrimAC/cityrp.yml` (default: `bukkit/src/main/resources/cityrp.yml`). It cancels Grim flags (and so
  setbacks) while a player is in a vehicle/XV seat, holds a Minefield Guns gun, has a CursorUI pointer/screen open,
  has a forced lying pose, has movement speed 0 (cuffs) or is pushed by a plugin. Other plugins are reached by
  reflection only (XVApi.vehicleOfRider, CursorUiApi.isPointerOpen/openScreen, PDC `minefieldguns:gun`).
- Build: `./gradlew :bukkit:shadowJar` needs a JDK 25 runtime (fabric-loom). Without the fabric toolchain,
  drop the `fabric` includes from settings.gradle.kts locally. Jar: `bukkit/build/libs/grimac-bukkit-*.jar`.
- Tuning: set `debug: true` in cityrp.yml to log suppressed flags; punishments stay Grim's default (alert/log only).
- Gun aim lock detection: `GunAim.java` (settings `aim:` in cityrp.yml). Hits are ignored. Every tick a gun
  holder's turn is compared with the turn the nearest-to-crosshair player's movement asked for (target position
  ping ticks back, shooter's own movement included). "lock": median difference near zero over a window while on
  the body center; "wall": following a moving player behind blocks. Staff alert (`/grim alerts`) + log only.
  Thresholds are first guesses; tune them from the console log with real players.
