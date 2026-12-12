# Architecture / layering (I-62, I-60, I-63, I-54)

Single `:app` module, flat package. Layering convention (enforced
by review until module split):

- **Pure policy** (no Android types, unit-tested): `*Policy`,
  `*Math`, `LaneSynthesis`, `RouteTapPolicy`, `GpsFeedIndicator`.
- **State**: `NavStateManager` is the shared phone/car state hub;
  persisted outboxes (`DestinationQueue`, `PendingPlaces`,
  `Bookmarks`) write transactionally with `commit()` (I-63).
- **Transport**: `CommaClient`, `NavigationManager`,
  `SgGalaxyClient`, `BleBridgeClient` — constructed at call sites
  today; new code should take them as parameters (manual DI)
  rather than constructing inside views.
- **Views**: Activities, `NavScreen`, renderers, dialogs. Views
  read state and call transport; they do not own business rules.

Outbox sync (I-60): `DestinationQueue`/`PendingPlaces` flush from
the CommaClient poll loop while phone or Android Auto is attached.
Guaranteed background sync needs WorkManager with LAN/BLE
constraints — sending to a comma while the app is closed changes
product behavior, so it stays a deliberate decision, not a silent
default.

Car map labels (I-54): stitch frames are raster tiles rotated for
heading-up, so baked-in labels rotate too. Mapbox static frames
are fetched pre-oriented (labels upright) and are preferred when
a token is available; full fix is vector rendering on the car
surface.
