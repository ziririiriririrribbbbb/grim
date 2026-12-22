# CityRP fork notes

- CityRP compatibility lives in `bukkit/.../platform/bukkit/cityrp/CityRPCompat.java`, settings in
  `plugins/GrimAC/cityrp.yml` (default: `bukkit/src/main/resources/cityrp.yml`). It cancels Grim flags (and so
  setbacks) while a player is in a vehicle/XV seat, holds a Minefield Guns gun, has a CursorUI pointer/screen open,
  has a forced lying pose, has movement speed 0 (cuffs) or is pushed by a plugin. Other plugins are reached by
  reflection only (XVApi.vehicleOfRider, CursorUiApi.isPointerOpen/openScreen, PDC `minefieldguns:gun`).
- Build: `./gradlew :bukkit:shadowJar` needs a JDK 25 runtime (fabric-loom). Without the fabric toolchain,
  drop the `fabric` includes from settings.gradle.kts locally. Jar: `bukkit/build/libs/grimac-bukkit-*.jar`.
- Tuning: set `debug: true` in cityrp.yml to log suppressed flags; punishments stay Grim's default (alert/log only).
- Gun aim lock detection: `AimAnalyzer` (common, pure math, tested with simulated hands and aimbots) fed by `AimWatch`
  (bukkit) on CLIENT_TICK_END, on the netty thread, with Grim's compensated player positions. "follow": the turn is a
  fixed share of the remaining angle, or equals the target's own movement (tuned on a real cheat test, 2026-12-22); "snap": one-tick turn onto a body from rest. Staff alert + log only.
  `aim.trace: true` writes the raw data to plugins/GrimAC/aim-trace.csv for tuning.
