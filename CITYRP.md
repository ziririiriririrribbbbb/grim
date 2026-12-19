# CityRP fork notes

- CityRP compatibility lives in `bukkit/.../platform/bukkit/cityrp/CityRPCompat.java`, settings in
  `plugins/GrimAC/cityrp.yml` (default: `bukkit/src/main/resources/cityrp.yml`). It cancels Grim flags (and so
  setbacks) while a player is in a vehicle/XV seat, holds a Minefield Guns gun, has a CursorUI pointer/screen open,
  has a forced lying pose, has movement speed 0 (cuffs) or is pushed by a plugin. Other plugins are reached by
  reflection only (XVApi.vehicleOfRider, CursorUiApi.isPointerOpen/openScreen, PDC `minefieldguns:gun`).
- Build: `./gradlew :bukkit:shadowJar` needs a JDK 25 runtime (fabric-loom). Without the fabric toolchain,
  drop the `fabric` includes from settings.gradle.kts locally. Jar: `bukkit/build/libs/grimac-bukkit-*.jar`.
- Tuning: set `debug: true` in cityrp.yml to log suppressed flags; punishments stay Grim's default (alert/log only).
