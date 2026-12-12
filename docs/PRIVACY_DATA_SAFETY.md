# Privacy & Data Safety — source of truth (I-75)

Policy: https://bogala.in/privacy/paramauto.html

ParamAuto has no accounts, ads, or analytics SDKs. Data leaves the
phone only to provide the feature the user invoked:

| Data | Sent to | Why |
|---|---|---|
| Search text + approximate location | Google Places / Photon (komoot) / Mapbox Search & Geocoding | destination search |
| Origin/destination coordinates | OSRM / Google Directions & Roads / Mapbox Directions | routing, speed limits |
| Map viewport / tile coordinates | Mapbox (incl. Tilequery) / Google Map Tiles / OpenStreetMap / OpenFreeMap / CARTO / Overpass / jsDelivr (map assets) | map tiles & POIs |
| Destination + trip state | The user's own comma (LAN/hotspot/BLE) or Galaxy cloud tunnel (firestar.link) | navigation sync |
| Mapbox/Google API keys the user entered | Only the respective provider, and the user's comma | tiles/search |

Stored on-device only: saved places, search cache, widget state,
crash/ANR reports, usage counters — all excluded from cloud backup
and device transfer (see res/xml backup rules). Release builds
strip info/warn logs (I-83). Deleting app data or uninstalling
removes everything; there is no server-side account to delete.
