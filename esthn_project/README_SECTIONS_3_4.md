# Sections 3 & 4 — Snake Scanner + Real-Time Backend

Adds to the existing ESTHN Android app (Sections 1–2) and provides the
Node.js backend it talks to.

## Section 3 — AI Snake Scanner (Android, `android/`)

```
android/app/src/main/
├── cpp/
│   ├── snake_classifier.h          # JNI declaration
│   ├── snake_classifier.cpp        # bilinear resize + normalize -> float tensor
│   └── CMakeLists.txt              # native build config
├── java/com/triage/sos/scanner/
│   ├── NativeImagePreprocessor.java  # YUV->RGBA (Java) + JNI bridge to C++
│   ├── SnakeClassifierModel.java     # TFLite interpreter wrapper
│   ├── SnakeScanResult.java          # result data class
│   ├── SnakeScannerResultCache.java  # hands result to SOSActivity
│   ├── FirstAidGuidelines.java       # offline WHO-aligned first-aid text
│   ├── HospitalLookupClient.java     # GET /api/v1/hospitals/nearest
│   └── SnakeScannerActivity.java     # CameraX + orchestration
├── res/layout/activity_snake_scanner.xml
├── res/values/scanner_resources.xml
├── AndroidManifest_scanner_snippet.xml   # merge into your manifest
└── build_gradle_dependencies_snippet.txt # merge into app/build.gradle (supersedes Section 1's copy)
```

**Setup steps:**
1. Drop `snake_classifier.tflite` (224×224×3 input, softmax output) and a
   matching `labels.txt` (format: `Species|VENOMOUS|TOXICITY_CLASS` per
   line) into `app/src/main/assets/`.
2. Merge the manifest snippet and Gradle dependencies into your project.
3. `SOSActivity.onLocationAcquired()` already has the three commented lines
   to read from `SnakeScannerResultCache` — uncomment them once this
   package is added, so a scan automatically enriches the SOS payload.

## Section 4 — Real-Time Backend (`backend/`)

```
backend/
├── server.js       # Express + Socket.IO + Twilio + PostGIS matching engine
├── package.json
└── .env.example    # copy to .env and fill in real values
```

**Setup steps:**
1. Apply the schema from `01_ARCHITECTURE_AND_SCHEMA.md` to a PostgreSQL 15
   + PostGIS 3.4 database (extensions, tables, `reserve_asv()` function).
2. `cd backend && cp .env.example .env` and fill in `DATABASE_URL` and
   Twilio credentials.
3. `npm install && npm start`.

**Endpoints:**
| Method | Path | Purpose |
|---|---|---|
| POST | `/api/v1/sos` | Ingest SOS alert, match + reserve hospital ASV stock, broadcast, SMS family |
| GET | `/api/v1/hospitals/nearest` | Used by `HospitalLookupClient` from the Snake Scanner screen |
| PATCH | `/api/v1/sos/:alertId/status` | Dispatch/ambulance status transitions |
| POST | `/api/v1/ambulances/:id/location` | Ambulance GPS ping (~5s cadence) |
| GET | `/health` | Liveness check |

Socket.IO rooms: `hospital:<hospital_id>`, `alert:<alert_id>`,
`dispatch:unmatched` — join via `join_hospital_room` / `join_alert_room` /
`join_unmatched_dispatch` events.

Set `USE_POSTGIS=false` in `.env` to run the matching engine on a pure-JS
Haversine fallback (no PostGIS extension required) — useful for local dev
against plain PostgreSQL.

## Section 5 — ER Dispatch Dashboard (`backend/public/dashboard.html`)

Static HTML file, served automatically by `server.js` via `express.static('public')`.

**Run it:**
1. Start the backend as above (`npm install && npm start`).
2. Open `http://localhost:8080/public/dashboard.html` — or deploy it separately
   (Netlify/Vercel/S3) and point it at your backend with query params:
   `dashboard.html?backend=https://your-api-url&hospital=hosp_0001`

**What it does:**
- Connects over Socket.IO, joins `hospital:<id>` and `dispatch:unmatched` rooms.
- Listens for `new_sos_alert`, `alert_status_update`, `ambulance_location_update`.
- Renders a patient card per alert: species/toxicity, live location link,
  ASV units available at your hospital, an estimated ETA, and a status badge.
- Action buttons call the real backend endpoints:
  - **Confirm ASV Reservation** → `PATCH /api/v1/sos/:id/status` (`ASV_RESERVED`)
  - **Dispatch Ambulance** → same endpoint (`AMBULANCE_DISPATCHED` + ambulance ID)
  - **Reroute Patient** → cancels the alert locally (`CANCELLED`) — there is
    **no reroute-to-another-hospital endpoint in server.js today**. If you need
    real reassignment, add a `POST /api/v1/sos/:id/reroute` route that re-runs
    `findEligibleHospitals` / `reserveAtFirstAvailable` excluding the current
    hospital, and releases the original reservation.

**Known gaps — fix before real deployment:**
1. **No authentication anywhere in server.js.** Any client can join any
   hospital's room or PATCH any alert's status. Add API keys or JWT auth,
   checked on the HTTP routes and on the `join_hospital_room` socket event,
   before this touches real patient data.
2. **CORS defaults to `*`** when `CORS_ALLOWED_ORIGINS` is unset. Fine for
   local dev, not for production — set it to your real dashboard origin(s).
3. **ETA is a straight-line estimate**, not real routing — it divides
   distance by an assumed ambulance speed. Swap in a Directions API call if
   ETA accuracy needs to be clinically trustworthy.
