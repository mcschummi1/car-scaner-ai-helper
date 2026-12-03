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
