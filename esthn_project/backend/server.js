/**
 * server.js — ESTHN Real-Time Backend Engine
 * Emergency Snakebite Triage & Hospital Network
 *
 * Stack: Node.js + Express + Socket.IO + Twilio + PostgreSQL/PostGIS
 *
 * Responsibilities (see 01_ARCHITECTURE_AND_SCHEMA.md for the full system
 * diagram and DB schema this file assumes is already applied):
 *
 *   1. POST /api/v1/sos
 *        Accepts an SOS alert (coordinates, snake species/toxicity guess,
 *        emergency contacts) from the Android app's HTTP path
 *        (HttpAlertSender.java) or from an SMS-to-HTTP gateway relay.
 *        Idempotent on `alert_uuid` so a device retry over SMS after a
 *        partial HTTP failure never creates a duplicate dispatch.
 *
 *   2. Matching engine
 *        GIS distance query (PostGIS ST_Distance / ST_DWithin, with a
 *        pure-JS Haversine fallback for environments without PostGIS) to
 *        find hospitals within radius that have an available ICU bed and
 *        antivenom stock (`asv_stock > 0`) for the bite's toxicity class,
 *        then reserves stock transactionally via the DB's reserve_asv()
 *        function (FOR UPDATE SKIP LOCKED — see architecture doc).
 *
 *   3. Socket.IO broadcast
 *        Pushes new alerts to the matched hospital's dispatch desk in
 *        real time, and relays ambulance GPS pings to whoever is tracking
 *        that dispatch (hospital dashboard + patient/family view).
 *
 *   4. Twilio SMS
 *        Notifies the patient's emergency contacts with coordinates and
 *        the assigned hospital as soon as a match is made.
 *
 * Run:
 *   cp .env.example .env   # fill in real values
 *   npm install
 *   npm start
 */

'use strict';

require('dotenv').config();

const express = require('express');
const http = require('http');
const cors = require('cors');
const helmet = require('helmet');
const morgan = require('morgan');
const rateLimit = require('express-rate-limit');
const { Pool } = require('pg');
const { Server: SocketIOServer } = require('socket.io');
const twilio = require('twilio');

// =========================================================
// CONFIG
// =========================================================

const PORT = parseInt(process.env.PORT || '8080', 10);
const DEFAULT_SEARCH_RADIUS_KM = parseFloat(process.env.DEFAULT_SEARCH_RADIUS_KM || '50');
const MAX_SEARCH_RADIUS_KM = parseFloat(process.env.MAX_SEARCH_RADIUS_KM || '200');
const USE_POSTGIS = process.env.USE_POSTGIS !== 'false'; // set false to force the JS Haversine fallback path

const CORS_ALLOWED_ORIGINS = (process.env.CORS_ALLOWED_ORIGINS || '')
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);

// Maps the on-device AI's toxicity classification to the ASV inventory
// type that treats it. Kept centralized here (rather than duplicated in
// the app) since it's the kind of clinical mapping that changes as new
// antivenom products are stocked.
const TOXICITY_TO_ASV_TYPE = {
  NEUROTOXIC: 'Polyvalent ASV (Big Four)',
  HEMOTOXIC: 'Polyvalent ASV (Big Four)',
  CYTOTOXIC: 'Polyvalent ASV (Big Four)',
  MYOTOXIC: 'Polyvalent ASV (Big Four)',
  UNKNOWN: 'Polyvalent ASV (Big Four)',
  NON_VENOMOUS: null, // no ASV needed
};

// =========================================================
// DB POOL
// =========================================================

const pool = new Pool({
  connectionString: process.env.DATABASE_URL,
  ssl: process.env.DATABASE_SSL === 'true' ? { rejectUnauthorized: false } : false,
  max: 20,
  idleTimeoutMillis: 30000,
});

pool.on('error', (err) => {
  console.error('[db] Unexpected error on idle client', err);
});

// =========================================================
// TWILIO
// =========================================================

const twilioClient = (process.env.TWILIO_ACCOUNT_SID && process.env.TWILIO_AUTH_TOKEN)
    ? twilio(process.env.TWILIO_ACCOUNT_SID, process.env.TWILIO_AUTH_TOKEN)
    : null;

async function sendFamilySms(toNumber, body) {
  if (!twilioClient) {
    console.warn('[twilio] Not configured — skipping SMS to', toNumber);
    return { skipped: true };
  }
  try {
    const message = await twilioClient.messages.create({
      to: toNumber,
      from: process.env.TWILIO_FROM_NUMBER,
      body,
    });
    return { sid: message.sid };
  } catch (err) {
    console.error('[twilio] Failed to send SMS to', toNumber, err.message);
    return { error: err.message };
  }
}

// =========================================================
// GEO HELPERS
// =========================================================

const EARTH_RADIUS_M = 6371000;

/** Pure-JS Haversine distance in meters — used as a fallback matching path
 *  for deployments/tests without PostGIS, and as a sanity cross-check. */
function haversineDistanceMeters(lat1, lon1, lat2, lon2) {
  const toRad = (deg) => (deg * Math.PI) / 180;
  const dLat = toRad(lat2 - lat1);
  const dLon = toRad(lon2 - lon1);
  const a =
      Math.sin(dLat / 2) ** 2 +
      Math.cos(toRad(lat1)) * Math.cos(toRad(lat2)) * Math.sin(dLon / 2) ** 2;
  const c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
  return EARTH_RADIUS_M * c;
}

// =========================================================
// MATCHING ENGINE
// =========================================================

/**
 * Finds hospitals within `radiusKm` of (lat, lon) that have an available
 * ICU bed and available stock of `asvType`, ordered nearest-first.
 * Returns rows shaped: { hospital_id, name, distance_m, icu_beds_available,
 * asv_available, phone_dispatch }.
 */
async function findEligibleHospitals(lat, lon, asvType, radiusKm, limit = 5) {
  if (USE_POSTGIS) {
    const radiusM = radiusKm * 1000;
    const { rows } = await pool.query(
        `SELECT h.hospital_id,
                h.name,
                h.phone_dispatch,
                ST_Distance(h.location, ST_MakePoint($1, $2)::geography) AS distance_m,
                h.icu_beds_available,
                (ai.vials_in_stock - ai.vials_reserved) AS asv_available
         FROM hospitals h
         JOIN asv_inventory ai ON ai.hospital_id = h.hospital_id
         WHERE h.is_active = TRUE
           AND h.icu_beds_available > 0
           AND ai.asv_type = $3
           AND (ai.vials_in_stock - ai.vials_reserved) > 0
           AND ST_DWithin(h.location, ST_MakePoint($1, $2)::geography, $4)
         ORDER BY distance_m ASC
         LIMIT $5`,
        [lon, lat, asvType, radiusM, limit]
    );
    return rows;
  }

  // Haversine fallback: pull active hospitals + stock in one join, then
  // filter/sort in JS. Fine at moderate hospital-table sizes; PostGIS is
  // strongly recommended for production scale (see idx_hospitals_geo).
  const { rows } = await pool.query(
      `SELECT h.hospital_id,
              h.name,
              h.phone_dispatch,
              ST_Y(h.location::geometry) AS lat,
              ST_X(h.location::geometry) AS lon,
              h.icu_beds_available,
              (ai.vials_in_stock - ai.vials_reserved) AS asv_available
       FROM hospitals h
       JOIN asv_inventory ai ON ai.hospital_id = h.hospital_id
       WHERE h.is_active = TRUE
         AND h.icu_beds_available > 0
         AND ai.asv_type = $1
         AND (ai.vials_in_stock - ai.vials_reserved) > 0`,
      [asvType]
  );

  return rows
      .map((r) => ({
        ...r,
        distance_m: haversineDistanceMeters(lat, lon, r.lat, r.lon),
      }))
      .filter((r) => r.distance_m <= radiusKm * 1000)
      .sort((a, b) => a.distance_m - b.distance_m)
      .slice(0, limit);
}

/** Tries to reserve ASV at each candidate hospital in order, using the
 *  transactional reserve_asv() DB function, until one succeeds (handles
 *  the race where stock is consumed between the SELECT and the reserve). */
async function reserveAtFirstAvailable(alertId, candidates, asvType, vialsNeeded = 1) {
  for (const hospital of candidates) {
    try {
      const { rows } = await pool.query(
          `SELECT reserve_asv($1, $2, $3, $4) AS reservation_id`,
          [alertId, hospital.hospital_id, asvType, vialsNeeded]
      );
      return { hospital, reservationId: rows[0].reservation_id };
    } catch (err) {
      // INSUFFICIENT_ASV_STOCK (raised by the DB function) means another
      // alert won the race for this hospital's last vials — try the next.
      console.warn(`[matching] Reservation failed at ${hospital.hospital_id}: ${err.message}`);
    }
  }
  return null;
}

// =========================================================
// EXPRESS APP
// =========================================================

const app = express();
const server = http.createServer(app);

const io = new SocketIOServer(server, {
  cors: {
    origin: CORS_ALLOWED_ORIGINS.length ? CORS_ALLOWED_ORIGINS : '*',
    methods: ['GET', 'POST'],
  },
});

app.use(helmet());
app.use(cors({ origin: CORS_ALLOWED_ORIGINS.length ? CORS_ALLOWED_ORIGINS : '*' }));
app.use(morgan(process.env.NODE_ENV === 'production' ? 'combined' : 'dev'));
app.use(express.json({ limit: '256kb' }));

// Serves backend/public/dashboard.html at e.g. http://localhost:8080/dashboard.html
// This is the ER dispatch console (Section 5). No auth is applied here —
// see README Section 5 notes before exposing this beyond local testing.
app.use(express.static('public'));

// SOS ingest gets a generous but bounded rate limit — this is a
// life-safety endpoint, so we limit per-IP abuse without risking
// throttling a real emergency retry storm.
const sosLimiter = rateLimit({
  windowMs: 60 * 1000,
  max: 30,
  standardHeaders: true,
  legacyHeaders: false,
  message: { error: 'Too many SOS requests from this address — if this is a real emergency, use the SMS fallback.' },
});

app.get('/health', (req, res) => {
  res.json({ status: 'ok', time: new Date().toISOString() });
});

// =========================================================
// POST /api/v1/sos — SOS ingest + matching + reservation + broadcast + SMS
// =========================================================

app.post('/api/v1/sos', sosLimiter, async (req, res) => {
  const body = req.body || {};
  const {
    alert_uuid,
    latitude,
    longitude,
    bite_timestamp,
    snake_species_guess,
    toxicity_class,
    ai_confidence,
    device_id,
    patient_name,
    patient_age,
    patient_phone,
    emergency_contact_phones,
    channel,
  } = body;

  // --- validation ---
  if (!alert_uuid || typeof alert_uuid !== 'string') {
    return res.status(400).json({ error: 'alert_uuid is required' });
  }
  if (typeof latitude !== 'number' || typeof longitude !== 'number' ||
      Number.isNaN(latitude) || Number.isNaN(longitude) ||
      latitude < -90 || latitude > 90 || longitude < -180 || longitude > 180) {
    return res.status(400).json({ error: 'valid latitude and longitude are required' });
  }

  const toxicityClass = TOXICITY_TO_ASV_TYPE.hasOwnProperty(toxicity_class) ? toxicity_class : 'UNKNOWN';
  const asvType = TOXICITY_TO_ASV_TYPE[toxicityClass];

  try {
    // --- idempotency: return the existing alert if we've already seen this UUID ---
    const existing = await pool.query(
        `SELECT alert_id, status, matched_hospital_id FROM sos_alerts WHERE alert_uuid = $1`,
        [alert_uuid]
    );
    if (existing.rows.length > 0) {
      return res.status(200).json({ deduped: true, alert: existing.rows[0] });
    }

    // --- insert the alert ---
    const insertResult = await pool.query(
        `INSERT INTO sos_alerts
           (alert_uuid, patient_name, patient_phone, patient_age, bite_location,
            bite_timestamp, snake_species_guess, toxicity_class, ai_confidence,
            channel, status, emergency_contact_phones, device_id)
         VALUES ($1, $2, $3, $4, ST_MakePoint($5, $6)::geography,
                 to_timestamp($7 / 1000.0), $8, $9, $10,
                 $11, 'PENDING', $12, $13)
         RETURNING alert_id, alert_uuid, created_at`,
        [
          alert_uuid,
          patient_name || null,
          patient_phone || null,
          patient_age || null,
          longitude, latitude,
          bite_timestamp || Date.now(),
          snake_species_guess || null,
          toxicityClass,
          ai_confidence || 0,
          channel || 'APP_HTTP',
          Array.isArray(emergency_contact_phones) ? emergency_contact_phones : null,
          device_id || null,
        ]
    );

    const alert = insertResult.rows[0];
    let matchedHospital = null;
    let reservation = null;

    // --- matching engine (skip ASV matching if the classifier is confident it's non-venomous) ---
    if (asvType) {
      await pool.query(`UPDATE sos_alerts SET status = 'MATCHING' WHERE alert_id = $1`, [alert.alert_id]);

      const candidates = await findEligibleHospitals(
          latitude, longitude, asvType, DEFAULT_SEARCH_RADIUS_KM
      );

      const reserved = await reserveAtFirstAvailable(alert.alert_id, candidates, asvType);
      if (reserved) {
        matchedHospital = reserved.hospital;
        reservation = reserved.reservationId;
      } else if (DEFAULT_SEARCH_RADIUS_KM < MAX_SEARCH_RADIUS_KM) {
        // Widen the net once before giving up.
        const widerCandidates = await findEligibleHospitals(
            latitude, longitude, asvType, MAX_SEARCH_RADIUS_KM
        );
        const widerReserved = await reserveAtFirstAvailable(alert.alert_id, widerCandidates, asvType);
        if (widerReserved) {
          matchedHospital = widerReserved.hospital;
          reservation = widerReserved.reservationId;
        }
      }

      if (matchedHospital) {
        await pool.query(
            `UPDATE sos_alerts SET matched_hospital_id = $1, updated_at = now() WHERE alert_id = $2`,
            [matchedHospital.hospital_id, alert.alert_id]
        );
      } else {
        await pool.query(
            `UPDATE sos_alerts SET status = 'PENDING', updated_at = now() WHERE alert_id = $1`,
            [alert.alert_id]
        );
        console.warn(`[matching] No eligible hospital found for alert ${alert.alert_id}`);
      }
    }

    // --- realtime broadcast to hospital dispatch desk ---
    const broadcastPayload = {
      alert_id: alert.alert_id,
      alert_uuid: alert.alert_uuid,
      latitude,
      longitude,
      snake_species_guess: snake_species_guess || null,
      toxicity_class: toxicityClass,
      ai_confidence: ai_confidence || 0,
      patient_name: patient_name || null,
      patient_phone: patient_phone || null,
      created_at: alert.created_at,
      matched_hospital: matchedHospital
          ? { hospital_id: matchedHospital.hospital_id, name: matchedHospital.name, distance_m: matchedHospital.distance_m }
          : null,
    };

    if (matchedHospital) {
      io.to(`hospital:${matchedHospital.hospital_id}`).emit('new_sos_alert', broadcastPayload);
    } else {
      // No specific match yet — broadcast to the general dispatch channel
      // so a human operator can triage manually.
      io.to('dispatch:unmatched').emit('new_sos_alert', broadcastPayload);
    }
    io.to(`alert:${alert.alert_id}`).emit('alert_status_update', {
      alert_id: alert.alert_id,
      status: matchedHospital ? 'ASV_RESERVED' : 'PENDING',
    });

    // --- Twilio SMS to family / emergency contacts ---
    const contacts = Array.isArray(emergency_contact_phones) ? emergency_contact_phones : [];
    const mapsLink = `https://maps.google.com/?q=${latitude},${longitude}`;
    const smsBody = matchedHospital
        ? `ESTHN ALERT: Snakebite emergency reported. Location: ${mapsLink}. Assigned hospital: ${matchedHospital.name}. Please contact them or head there directly.`
        : `ESTHN ALERT: Snakebite emergency reported. Location: ${mapsLink}. Hospital matching in progress — dispatch has been notified.`;

    const smsResults = await Promise.all(contacts.map((phone) => sendFamilySms(phone, smsBody)));

    return res.status(201).json({
      alert_id: alert.alert_id,
      alert_uuid: alert.alert_uuid,
      status: matchedHospital ? 'ASV_RESERVED' : 'PENDING',
      matched_hospital: matchedHospital
          ? {
            hospital_id: matchedHospital.hospital_id,
            name: matchedHospital.name,
            phone_dispatch: matchedHospital.phone_dispatch,
            distance_m: matchedHospital.distance_m,
          }
          : null,
      reservation_id: reservation,
      family_sms_results: smsResults,
    });
  } catch (err) {
    console.error('[POST /api/v1/sos] Failed to process alert', err);
    return res.status(500).json({ error: 'Internal error processing SOS alert. Please retry — the SMS fallback path is independent of this API.' });
  }
});

// =========================================================
// GET /api/v1/hospitals/nearest — used by SnakeScannerActivity
// =========================================================

app.get('/api/v1/hospitals/nearest', async (req, res) => {
  const lat = parseFloat(req.query.lat);
  const lon = parseFloat(req.query.lon);
  const toxicityClass = TOXICITY_TO_ASV_TYPE.hasOwnProperty(req.query.toxicity_class)
      ? req.query.toxicity_class
      : 'UNKNOWN';
  const radiusKm = Math.min(
      parseFloat(req.query.radius_km) || DEFAULT_SEARCH_RADIUS_KM,
      MAX_SEARCH_RADIUS_KM
  );

  if (Number.isNaN(lat) || Number.isNaN(lon)) {
    return res.status(400).json({ error: 'lat and lon query params are required' });
  }

  const asvType = TOXICITY_TO_ASV_TYPE[toxicityClass];
  if (!asvType) {
    return res.json({ hospitals: [] }); // non-venomous — no ASV lookup needed
  }

  try {
    const candidates = await findEligibleHospitals(lat, lon, asvType, radiusKm, 5);
    res.json({
      hospitals: candidates.map((h) => ({
        hospital_id: h.hospital_id,
        name: h.name,
        distance_m: Math.round(h.distance_m),
        asv_available: h.asv_available,
        icu_beds_available: h.icu_beds_available,
        phone_dispatch: h.phone_dispatch,
      })),
    });
  } catch (err) {
    console.error('[GET /api/v1/hospitals/nearest] Query failed', err);
    res.status(500).json({ error: 'Internal error looking up hospitals' });
  }
});

// =========================================================
// PATCH /api/v1/sos/:alertId/status — dispatch/ambulance status updates
// =========================================================

const VALID_STATUSES = [
  'PENDING', 'MATCHING', 'MATCHED', 'ASV_RESERVED',
  'AMBULANCE_DISPATCHED', 'EN_ROUTE', 'ARRIVED', 'TREATED', 'CANCELLED', 'EXPIRED',
];

app.patch('/api/v1/sos/:alertId/status', async (req, res) => {
  const { alertId } = req.params;
  const { status, assigned_ambulance_id } = req.body || {};

  if (!VALID_STATUSES.includes(status)) {
    return res.status(400).json({ error: `status must be one of: ${VALID_STATUSES.join(', ')}` });
  }

  try {
    const { rows } = await pool.query(
        `UPDATE sos_alerts
         SET status = $1,
             assigned_ambulance_id = COALESCE($2, assigned_ambulance_id),
             updated_at = now()
         WHERE alert_id = $3
         RETURNING alert_id, status, matched_hospital_id, assigned_ambulance_id`,
        [status, assigned_ambulance_id || null, alertId]
    );

    if (rows.length === 0) {
      return res.status(404).json({ error: 'Alert not found' });
    }

    const updated = rows[0];
    io.to(`alert:${alertId}`).emit('alert_status_update', updated);
    if (updated.matched_hospital_id) {
      io.to(`hospital:${updated.matched_hospital_id}`).emit('alert_status_update', updated);
    }

    res.json(updated);
  } catch (err) {
    console.error('[PATCH /api/v1/sos/:alertId/status] Failed', err);
    res.status(500).json({ error: 'Internal error updating alert status' });
  }
});

// =========================================================
// POST /api/v1/ambulances/:ambulanceId/location — GPS ping (every ~5s)
// =========================================================

app.post('/api/v1/ambulances/:ambulanceId/location', async (req, res) => {
  const { ambulanceId } = req.params;
  const { latitude, longitude, alert_id } = req.body || {};

  if (typeof latitude !== 'number' || typeof longitude !== 'number') {
    return res.status(400).json({ error: 'valid latitude and longitude are required' });
  }

  try {
    await pool.query(
        `UPDATE ambulances
         SET current_location = ST_MakePoint($1, $2)::geography, last_ping_at = now()
         WHERE ambulance_id = $3`,
        [longitude, latitude, ambulanceId]
    );
    await pool.query(
        `INSERT INTO ambulance_location_log (ambulance_id, location)
         VALUES ($1, ST_MakePoint($2, $3)::geography)`,
        [ambulanceId, longitude, latitude]
    );

    const pingPayload = { ambulance_id: ambulanceId, latitude, longitude, ts: Date.now() };

    if (alert_id) {
      io.to(`alert:${alert_id}`).emit('ambulance_location_update', pingPayload);
    }

    const hospitalRow = await pool.query(
        `SELECT hospital_id FROM ambulances WHERE ambulance_id = $1`, [ambulanceId]
    );
    if (hospitalRow.rows[0]?.hospital_id) {
      io.to(`hospital:${hospitalRow.rows[0].hospital_id}`).emit('ambulance_location_update', pingPayload);
    }

    res.status(204).send();
  } catch (err) {
    console.error('[POST /api/v1/ambulances/:id/location] Failed', err);
    res.status(500).json({ error: 'Internal error recording ambulance location' });
  }
});

// =========================================================
// SOCKET.IO — real-time rooms
// =========================================================

io.on('connection', (socket) => {
  socket.on('join_hospital_room', (hospitalId) => {
    if (typeof hospitalId === 'string') socket.join(`hospital:${hospitalId}`);
  });

  socket.on('join_alert_room', (alertId) => {
    if (typeof alertId === 'string') socket.join(`alert:${alertId}`);
  });

  socket.on('join_unmatched_dispatch', () => {
    socket.join('dispatch:unmatched');
  });

  socket.on('disconnect', () => {
    // Socket.IO auto-cleans room membership on disconnect — nothing to do here.
  });
});

// =========================================================
// ERROR HANDLING + 404
// =========================================================

app.use((req, res) => {
  res.status(404).json({ error: 'Not found' });
});

// eslint-disable-next-line no-unused-vars
app.use((err, req, res, next) => {
  console.error('[unhandled]', err);
  res.status(500).json({ error: 'Internal server error' });
});

// =========================================================
// STARTUP + GRACEFUL SHUTDOWN
// =========================================================

server.listen(PORT, () => {
  console.log(`[esthn-backend] Listening on port ${PORT} (PostGIS matching: ${USE_POSTGIS ? 'on' : 'off, using Haversine fallback'})`);
});

async function shutdown(signal) {
  console.log(`[esthn-backend] Received ${signal}, shutting down gracefully...`);
  server.close(async () => {
    await pool.end();
    process.exit(0);
  });
  // Force-exit if graceful shutdown hangs.
  setTimeout(() => process.exit(1), 10000).unref();
}

process.on('SIGTERM', () => shutdown('SIGTERM'));
process.on('SIGINT', () => shutdown('SIGINT'));

module.exports = { app, server, io, pool };
