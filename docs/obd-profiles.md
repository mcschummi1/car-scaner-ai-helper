# OBD layer: what was extracted, and how to add a vehicle profile

This module (`:obd-diagnostics`) is a clean-room Kotlin rewrite of the ELM327 communication
behavior observed in Car Scanner ELM OBD2 (v2.2.53, .NET MAUI/AOT build). It contains **no**
code or assets from that app.

## What the analysis of the source app confirmed (and what was not in it)

Confirmed from the app's localized settings strings and native string tables:

| Behavior | Evidence in the source app |
| --- | --- |
| Combined `ATZ;ATE0` warm-up | single combined init line, used because many clones only answer to it |
| `ATTA` + `ATCER` recovery | "ELM327 v2.2 with faulty firmware" fallback pair |
| `ATCRA` receive filtering | "ATCRA optimization" toggle |
| `ATST 32` | default request timeout (85 references) |
| `ATR0` long responses off | 29 references ("long CAN requests") |
| `ATSH` header control, `ATS0` spaces off, `ATRV` voltage | present |
| Functional addressing default, **physical for some makes** | the app warns that functional addressing is "not recommended for VAG, Renault/Nissan/Dacia, Hyundai/Kia 2015+, Dodge" |

**Not present in the APK (verified):** Duster/Sandero/K4M/K9K vehicle profiles, DF (manufacturer)
code tables, custom PID headers or byte formulas. The app fetches vehicle-specific data at
runtime and `cs_profiles.dat` is only an anti-tamper hash manifest (`CSINT1` + SHA-256 of APK
files). The two bundled profiles are therefore seeded from **standard SAE OBD-II PIDs with their
official formulas**, with community-reference healthy ranges, and the DF tables ship empty by
design: contributors add real, sourced values via pull requests below.

## Layout

```
obd-diagnostics/
└── src/main/
    ├── assets/profiles/          # one JSON file per vehicle
    └── java/com/sebialex/agent/obd/
        ├── elm327/               # transport + AT layer (BLE, SPP, protocol)
        ├── profile/              # JSON schema, formula evaluator, repository
        ├── analysis/             # operating states + deterministic baseline comparison
        ├── diag/                 # DiagnosticSnapshot (the AI handoff)
        ├── net/                  # TinyFish grounding, OpenAI-compatible BYOK client
        └── storage/              # SQLite: replaced parts + fix cache
```

## JSON profile schema

One file per vehicle in `src/main/assets/profiles/`, id == file name:

```jsonc
{
  "id": "renault_clio_1.2_h4m",
  "make": "Renault", "model": "Clio", "engineCode": "H4M", "engineName": "1.2 TCe (H4M)",
  "fuel": "PETROL",                    // PETROL | DIESEL | HYBRID | LPG
  "yearFrom": 2013, "yearTo": 2019,
  "protocol": {                        // ELM327 setup for this ECU
    "sp": "6",                         // ATSP value ("0" = auto)
    "requestHeader": "7E0",            // ATSH (7DF functional / 7E0 physical)
    "responseFilter": "7E8",           // ATCRA
    "flowControlHeader": "7E0",        // ATFCSH
    "flowControlData": "300000",       // ATFCSD
    "physicalAddressing": true         // 7E0 -> 7E8 instead of 7DF broadcast
  },
  "pids": [                            // polled in order
    {
      "id": "rpm",                     // stable key used by healthyRanges
      "label": "Engine RPM", "unit": "rpm",
      "request": "010C",               // mode+PID (standard or 21/22 enhanced)
      "bytes": 2,                      // response data bytes consumed
      "formula": "(A*256+B)/4",        // over raw bytes A,B,C,D
      "plausibilityMin": 0, "plausibilityMax": 8000
    }
  ],
  "healthyRanges": {                   // per operating state, per pid id
    "WARM_IDLE": {
      "rpm": { "min": 700, "max": 850 },
      // optional explicit QUESTIONABLE zone; derived as 15% past each bound when absent:
      // "rpm": { "min": 700, "max": 850, "warnMin": 620, "warnMax": 930 }
      "o2_front": { "oscillating": true, "min": 0.10, "max": 0.85, "oscillationSpread": 0.3 }
    }
  },
  "dfCodes": { "DF053": "description from a real, citable source" },  // start empty, add sourced
  "notes": ["free text shown in the app"]
}
```

### Rules for a profile pull request

1. **Formulas**: standard SAE PIDs → the official formula (see SAE J1979). Enhanced PIDs → cite
   the source in `notes` (factory manual, verified captures on a real car, established community
   documentation).
2. **Healthy ranges**: label them as measured on real cars in `notes`; never guess a number.
3. **DF codes**: only with a citable source (service documentation). The parser also falls back
   to generic SAE descriptions for `P/C/B/U` codes, so unknown codes still display something.
4. **No code changes needed**: the analyzer, transports and UI read everything from JSON.

### Formula mini-language

`A`..`D` are the raw response bytes (A = first data byte). Allowed: numbers, `+ - * / ( )`,
unary minus. Nothing else — the evaluator is a small parser, so contributor JSON can never
execute code.

## Deterministic analyzer (runs before the AI)

`DiagnosticAnalyzer` classifies each sample into `COLD_START` (< 40 °C coolant), `WARM_IDLE`
(≥ 80 °C, 700–850 rpm, standing), `HIGH_IDLE_2500` (2300–2700 rpm, standing), `OVERRUN` (closed
throttle > 2000 rpm) or `TRANSIENT`, then compares each reading with the active profile's
ranges for that state and emits plain labels like:

```
Intake manifold pressure: 47 kPa [HIGH - expected 30-36 kPa]
Front O2 (lambda) sensor voltage: 0.72 V [NOT OSCILLATING - moved only 0.02 V over 6 samples, expected >= 0.3 V]
```

Lambda (`oscillating: true`) sensors are judged over a rolling window of samples instead of a
single value. All of this lands in the `DiagnosticSnapshot`, which is formatted into a compact
pre-labeled prompt for the AI — so small on-device models never do time-series math themselves.

## In-app custom profiles

Settings > Car > **Custom profiles** opens a full editor: create, edit, delete, import (paste
JSON) and export (copy JSON) profiles without a computer. User profiles are stored in
`filesDir/user_profiles/` and win over a bundled asset with the same id, so a community JSON
can be dropped in to fix a bundled profile. The live scanner lists user profiles the next
time it is opened.

## Bundled catalog and code tables

The catalog (40 profiles) covers the Dacia/Renault engine families first, then VAG, BMW and
the rest of the common European-market brands:

- **Dacia/Renault (K9K diesel, K4M/K7J petrol)**: Sandero (dCi + TCe), Duster (dCi + petrol),
  Logan (dCi + 1.4 MPI), Symbol 1.5 dCi, Modus 1.2 TCe, Clio, Captur, Megane; the Nissan
  Qashqai 1.5 dCi shares the Renault-built K9K and therefore the same DF table. K9K profiles
  include the enhanced mode-22 DPF/engine DIDs.
- **VAG**: VW Golf 3 (AAM/ABS/ADZ), Golf 6/Passat (TDI + TSI), Audi A3, Škoda Octavia,
  Seat Ibiza — with both the 5-digit VAG codes (as VCDS shows them) and their OBD-II
  P-code equivalents. The Golf 3 profile carries an explicit warning: it mostly speaks
  KWP1281, which an ELM327 cannot talk to.
- **BMW**: 320d (N47) and 320i (N46/N43) with the DME hex-code table (mostly the petrol
  N4x/N5x family; the diesel DDE 4xxx codes are not bundled yet).
- **Others** (generic SAE P-codes, decoded by the built-in fallback): Mercedes A 140 (pre-EOBD
  warning) and C 220 CDI, Opel Astra/Corsa, Ford Focus/Fiesta, Peugeot 308, Citroën Berlingo,
  Toyota Corolla/Yaris/Auris/Prius (hybrid), Honda Civic i-CTDi, Kia cee'd, Chevrolet Cruze.
- **Universal** (3): `universal_petrol_obd2`, `universal_diesel_obd2`, `universal_hybrid_obd2` —
  generic EOBD fallback profiles with deliberately widened idle/sensor ranges for any car
  without a model-specific profile. Every bundled profile now also samples vehicle speed (011D)
  and ambient air temperature (0146), which feed the trip journal and the weather context.

## Trip journal, bands and the live bridge

- **Three-band verdicts**: every healthy range derives a QUESTIONABLE zone (15% past each
  bound) and a CRITICAL zone. Critical values are reported even when the engine runs fine —
  modern ECUs compensate early faults for months, and "feels fine" must never hide them.
- **Trip journal**: recorded automatically while the scanner is connected. Distance (OBD
  wheelspeed + GPS), fuel from MAF (or a MAP speed-density estimate, labeled as such),
  idle/urban/mixed/highway/off-road share (from speed + throttle + RPM patterns, never fuel),
  stops, a 0-100 engine smoothness score, wheelspin (OBD vs GPS speed disagreement), rev-limiter
  events, cold-engine enrichment, ambient temperature and phone charging share. Stored in plain
  SQLite (`obd_trips.db`), capped at 200 trips with per-minute aggregates so RAM stays flat.
- **Garage**: adapters are bound to profiles by MAC, so the right car is selected automatically
  when an adapter connects.
- **Fault watcher**: while connected, entering the CRITICAL band or a newly stored fault code
  posts a (deduplicated) notification — even when the engine feels fine. Toggle in Settings >
  Car scanner.
- **Freeze frame**: reading fault codes also captures mode-02 conditions (RPM, speed, load,
  temperatures, trims at the moment the fault stored).
- **Fix guides**: the most common codes (P0171, P0299, P0401, P0128, P0420, P0300, P0087,
  P0234, P2002, P0101, P0135, DF053) ship with an offline step-by-step guide and verify targets.
- **Mechanic report**: one plain-text report with the snapshot, findings, fault codes + guides,
  freeze frame, trip journal and replaced parts — shareable to any app (WhatsApp, email,
  print-to-PDF).
- **Device flavors**: `s24`, `s22`, `universal`, `j3`, `a71` build-time tuning presets (poll
  rate, history size, eco mode), refined at runtime by real device specs (RAM, ABIs, charging).
  The on-device AI model only loads when an arm64 ABI exists (32-bit ROMs like the J3's are
  detected dynamically, not hardcoded off).
- **Local model tiers**: on-device diagnoses scale the prompt to the model — tiny (SmolLM2
  135M/230M/350M), small (Qwen3 0.6B, LFM2.5 1.2B, Gemma 4 E2B) or full (cloud) — and the
  answer validator checks that causes + a check (+ a verify target beyond tiny) came back.

### Data sources used

- Renault/Dacia **DF table**: CarCoding's public DF database, cross-checked against the
  DF↔OBD-II pairings on gowtuning.com, eobdcode.com and renaultforums.co.uk (they agree on
  the CLIP numbering). DF numbers are per-ECU on Renault — the same number read from the ABS
  or UCH can mean something else, and CLIP status codes (CO, CC.0, CC.1, 1.DEF) narrow the
  real cause.
- **K9K enhanced PIDs**: MIT-licensed MeganeClubUkraine/k9k_pids, verified against the
  real-capture DIDs in ptz0n/kangoo-obd (soot mass, differential pressure, regeneration
  counters, temperatures). Regeneration-status bitmasks (2434/246D/2166) are excluded: the
  formula mini-language has no bitwise operators by design.
- **VAG table**: Stedmans Garage's VW/Audi DTC guide (VAG 5-digit ↔ P-code ↔ description)
  plus the Bentley DTC tables. Generic P0xxx entries follow the standard
  `VAG number = 16384 + P number` relation.
- **BMW table**: the public mechanicalee BMW hex-code reference (DME, N45/N46/N52/N53/N54/N55
  family) plus the F-generation codes (102002, 120308) documented on 1addicts.

Every table is a starting point, not gospel — corrections and additions are welcome as pull
requests, ideally citing the source for each new entry.

## Agent ↔ car bridge

The scanner stores its latest `DiagnosticSnapshot` in a process-wide hub, and the chat agent
has three car tools:

- **`car_data`** — the latest snapshot: vehicle, operating state, live readings, the
  pre-computed anomalies, fault codes with descriptions and the "already replaced" parts list.
  States how old the scan is; fails with a hint when no scan has been made yet.
- **`car_live_data`** (seconds = 5-120) — watches the live stream while the Scanner is open and
  returns per-sensor trends: first → last, min/max/avg, rising/falling/fluctuating direction,
  and the operating states seen. Fails when the last sample is older than 20 s.
- **`car_trips`** — the trip journal: recorded trips with distance, fuel and L/100km, road mix,
  smoothness, wheelspin, limiter events and the engine-health notes.
