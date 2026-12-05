# PolarECG — Development Plan

Personal Android app for **continuous, real-time, on-device ECG monitoring** with a **Polar H10**
chest strap. Main goal: detect and quantify **premature beats (PVCs / PACs)** live, and compute
**HRV** that is not corrupted by those beats. Only metrics and short ECG clips around events are
stored long-term; nothing leaves the phone.

- Target phone: **Nothing Phone 3a, Android 16** (`minSdk 36` is fine for this).
- Sensor: **Polar H10** (the only Polar sensor that streams raw ECG).
- Out of scope for now: sleep staging (see [§10](#10-later--maybe)).

> **Not a medical device.** This app is for personal insight. If it shows a high PVC burden
> (roughly >10 % of beats), runs of 3+ PVCs, or long pauses, confirm with a cardiologist / Holter.

---

## Table of contents

1. [How to use this document](#1-how-to-use-this-document)
2. [What the hardware gives us](#2-what-the-hardware-gives-us)
3. [Known pitfalls (read before coding)](#3-known-pitfalls-read-before-coding)
4. [Architecture](#4-architecture)
5. [Why Kotlin-first, and where Python fits](#5-why-kotlin-first-and-where-python-fits)
6. [Phases and tasks](#6-phases-and-tasks)
7. [Algorithms in detail](#7-algorithms-in-detail)
8. [Data model and storage](#8-data-model-and-storage)
9. [Validation strategy](#9-validation-strategy)
10. [Later / maybe](#10-later--maybe)
11. [Glossary](#11-glossary)

---

## 1. How to use this document

Every task has an ID (e.g. `P1.3`) and an owner tag:

| Tag | Meaning |
|---|---|
| **[AI]** | Good fit for an AI coding assistant. Give it the task ID and point it at this file. |
| **[YOU]** | Needs a human: physical device, wearing the strap, judgement, labeling, decisions. |
| **[YOU+AI]** | AI writes it, you review/test/tune; or a good task for you to learn Kotlin on, with AI help. |

Owner tags are suggestions — reassign freely.

**Working with AI on this project**

- One task (or a few small related ones) per session. Say: *"Do task P1.4 from docs/DEVELOPMENT_PLAN.md"*.
- Each task has **Done when** criteria — ask the AI to meet them and tell you how to verify.
- Ask the AI to explain any Kotlin it writes that you don't understand; that is the fastest way to learn.
- Tick tasks off here (`- [x]`) as they finish so the next session knows the state.
- Never commit recordings or personal health data to git — keep them in `data/` (git-ignored).

---

## 2. What the hardware gives us

The H10 exposes three useful streams over Bluetooth Low Energy (BLE). We use **all three at once**.

| Stream | Source | Rate | What we use it for |
|---|---|---|---|
| **ECG** | Polar PMD service (via Polar BLE SDK) | **130 Hz**, values in µV, sent in frames of ~70 samples with a sensor timestamp | Beat detection, beat **shape** (morphology) → PVC/PAC classification, event clips |
| **Accelerometer (ACC)** | Polar PMD service | 25/50/100/200 Hz, 3 axes, mG | Detect movement → reject motion artifacts; later sleep/wake, posture |
| **HR + RR intervals** | Standard BLE Heart Rate service | ~1 notification/s, RR in 1/1024 s | Very precise beat-to-beat **timing** for HRV; cross-check of our detector |

What this means in practice:

- **130 Hz is a low sampling rate** (the strap's timestamps show 130.27 Hz in practice; time always follows its clock, see P3.6). One sample every 7.7 ms. Fine for finding beats and judging
  their shape, but R-peak timing from ECG alone is coarse. We refine peaks with interpolation
  (§7.2), and use H10's own RR intervals where precise timing matters.
- **The H10 cannot store ECG internally.** If the phone is out of range or the app dies, that data
  is gone. Reliability of the phone side is therefore the #1 engineering problem.
- **Battery:** streaming ECG + ACC drains the CR2025 coin cell much faster than HR-only use.
  We measure it (task P1.9) and plan replacements accordingly.
- **Connection slots:** close Polar Flow / Polar Beat / other HR apps — they can occupy the H10's
  connection and block or disturb ours.
- **Lead:** H10 records one lead across the chest. It is *similar to* a chest lead, not identical
  to the standard leads in medical databases. QRS polarity and T-wave size vary per person.

---

## 3. Known pitfalls (read before coding)

These are the problems that typically kill projects like this. Each one maps to concrete tasks.

1. **Android kills background apps.** Overnight, Android will stop a normal app. We need a
   *foreground service* (persistent notification), battery-optimization exemption, and automatic
   reconnect with back-off. Every gap must be **logged**, never silently ignored.
   → P1.4, P1.5, P1.6
2. **Dry electrodes lose contact** (lying on side, electrodes drying, strap shifting). Noise looks
   like strange beats. Every beat and every time window gets a **signal quality** score, and bad
   segments are excluded from metrics. → P3.4
3. **Motion artifacts and big T-waves mimic PVCs.** A detector that double-counts T-waves or
   treats a movement spike as a beat will report a fake PVC burden. Use ACC to flag motion and
   test against T-wave-heavy recordings. → P3.2, P3.4
4. **Premature beats destroy HRV numbers.** One PVC + its pause can double a 5-minute RMSSD.
   Ectopic beats must be detected **before** HRV is computed, and intervals touching them excluded.
   → P5.5
5. **PAC vs PVC at 130 Hz, single lead.**
   - PVC: early, *wide and differently shaped* QRS, usually followed by a full compensatory pause → detectable.
   - PAC: early but *normal-looking* QRS; the proof (an abnormal P-wave) is often not visible at
     130 Hz on this lead. Realistically we label these **"S" = premature with normal shape (likely
     supraventricular)**, not "certain PAC".
6. **"Metrics only" makes validation impossible at first.** During development we record **all
   raw data** (≈ 30–50 MB/day — cheap) so algorithms can be replayed and tuned. In normal use we
   keep only metrics + **10–20 s ECG clips** around each event, plus a rolling buffer of the last
   few minutes. Raw recording stays available as a developer toggle. → P1.7, P5.4
7. **Clocks drift.** The sensor clock and the phone clock disagree and drift. Store a mapping per
   connection and everything in **UTC**, so time zones / daylight saving don't break day boundaries. → P1.8
8. **Causal vs offline filtering differ.** A real-time (causal) filter delays and slightly reshapes
   the signal compared to offline zero-phase filters (e.g. Python `filtfilt`). If we prototype with
   one and ship the other, results won't match. Solution: run *the same Kotlin code* offline. → §5
9. **Public arrhythmia databases ≠ our sensor.** MIT-BIH is 360 Hz, different leads, 1970s
   hardware. Resampled to 130 Hz it's a good sanity check, but **your own labeled beats** (and your
   existing analysis tool's output) are the real ground truth. → §9
10. **Alert fatigue.** No night-time alerts by default. Morning summary instead; optional alerts
    only for rare, severe patterns, configurable.

---

## 4. Architecture

```
 Polar H10
    │  BLE
    ▼
┌───────────────────────────── :app (Android) ─────────────────────────────┐
│ AcquisitionService (foreground, type connectedDevice)                    │
│   Polar BLE SDK ─► ECG frames, ACC frames, HR/RR   + ConnectionLog (gaps) │
│        │                                                                  │
│        ├─► RawRecorder (dev toggle) ─► data files                         │
│        ├─► RingBuffer (last N minutes ECG) ─► event clips                 │
│        ▼                                                                  │
│   ┌──────────────── :core-dsp (pure Kotlin, no Android) ───────────────┐  │
│   │ Filters → QRS detector → peak refine → Signal quality → Features   │  │
│   │   → Beat classifier (N / S / V / Q) → Pattern detector (couplets,  │  │
│   │     runs, bigeminy…) → Metrics (HR, burden, HRV windows)           │  │
│   └────────────────────────────────────────────────────────────────────┘  │
│        ▼                                                                  │
│   Room database (beats, summaries, HRV, events, gaps, labels)             │
│        ▼                                                                  │
│   Compose UI: Live · Summary · Events/Review · Diagnostics · Settings     │
└───────────────────────────────────────────────────────────────────────────┘

 PC side:
   :tools:cli (Kotlin JVM) — runs :core-dsp over recordings / MIT-BIH → CSV
   analysis/ (Python)      — plots CSVs, scores against reference annotations
```

### Modules

| Module | Type | Contents | Depends on |
|---|---|---|---|
| `:app` | Android app | BLE, service, storage, UI | `:core-dsp` |
| `:core-dsp` | Pure Kotlin/JVM library | All signal processing and classification. **No Android imports.** | — |
| `:tools:cli` | Kotlin/JVM console app | Reads recordings / PhysioNet records, runs `:core-dsp`, writes CSV | `:core-dsp` |
| `analysis/` | Python scripts (not Gradle) | Plotting, scoring, downloading MIT-BIH | reads CSV |

**Rule:** anything that is math goes in `:core-dsp`. This makes it testable with plain unit tests on
the PC (fast, no phone), and lets the CLI run *exactly* the code the phone runs.

### Data flow & threading (app)

- Polar SDK delivers data on background threads (RxJava). The service forwards frames into a single
  processing thread/coroutine (one at a time, in order).
- ECG frame (~0.5 s of data) → DSP → zero or more finished beats. A beat is "finished" only when the
  **next** beat is found (we need the following RR interval to judge compensatory pause), so
  classification latency is ~1–2 s. That is "real time" for our purposes.
- DB writes are batched (e.g. every 5–10 s) to save battery.
- UI observes state via Kotlin `Flow`s; UI being closed must not affect the service.

---

## 5. Why Kotlin-first, and where Python fits

Writing algorithms in Python first and then re-writing them in Kotlin means **two implementations**
that must be kept identical — painful, especially when you are not fluent in Kotlin.

Instead:

- **All algorithms are written once, in Kotlin**, in `:core-dsp`.
- On the PC, `:tools:cli` runs `:core-dsp` on a recording and writes CSV
  (beat times, class, quality, HRV windows…).
- **Python is only a viewer/scorer**: short scripts that plot the CSVs on top of the ECG and compute
  accuracy against reference annotations (`wfdb` reads PhysioNet databases; `matplotlib` plots).
  You only need to run them; AI writes and maintains them.
- Python becomes "real" only if we later train a neural network (training happens in PyTorch,
  then the model is exported to run on the phone) — Phase 7, optional.

---

## 6. Phases and tasks

Rough effort estimates assume part-time work with AI assistance.

### Phase 0 — Project setup (≈ 1 day)

- [x] **P0.1 [YOU]** Run `git init` and make a first commit. Create a private remote if you want backups.
- [x] **P0.2 [AI]** Add `data/`, `analysis/.venv/`, `*.bin`, `*.csv.gz` etc. to `.gitignore`.
- [x] **P0.3 [YOU]** Update H10 firmware via Polar Flow app (ECG streaming needs recent firmware),
  then **force-close Polar Flow** and disable its background activity while testing.
- [x] **P0.4 [AI]** Create modules `:core-dsp` (Kotlin JVM library) and `:tools:cli` (Kotlin JVM
  application), wire `:app` → `:core-dsp`. Note: the project uses AGP 9 with built-in Kotlin for
  Android; JVM modules need the `org.jetbrains.kotlin.jvm` plugin at the same Kotlin version
  (2.2.10 in `gradle/libs.versions.toml`).
  **Done when:** `./gradlew build` passes and a trivial test in `:core-dsp` runs.
- [x] **P0.5 [AI]** Add Polar BLE SDK dependency (check the latest release on GitHub
  `polarofficial/polar-ble-sdk` for the correct coordinates — it has historically been published via
  JitPack and needs RxJava3).
  **Done when:** app builds with the SDK.
- [x] **P0.6 [AI]** Create `CLAUDE.md` / README pointer to this plan (done if already present).

### Phase 1 — Reliable acquisition (≈ 1–2 weeks) ⭐ most important

Goal: the app connects to the H10, streams ECG + ACC + RR all night, survives Android, records raw
data, and logs every gap. Everything else depends on this.

- [x] **P1.1 [AI]** Permissions & manifest: `BLUETOOTH_SCAN` (with `neverForLocation`),
  `BLUETOOTH_CONNECT`, `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`,
  `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `WAKE_LOCK`.
  Runtime permission flow in UI with clear explanations.
- [x] **P1.2 [AI]** Device pairing screen: scan, show H10 by device ID, save chosen device ID.
- [x] **P1.3 [AI]** `PolarConnection` wrapper around the SDK: connect, start ECG (130 Hz),
  ACC (e.g. 50 Hz, ±8 g), HR/RR. Expose Kotlin `Flow`s of typed frames
  (`EcgFrame(sensorTimeNs, phoneTimeMs, samplesUv: IntArray)`, etc.).
- [x] **P1.4 [AI]** `AcquisitionService`: foreground service (`connectedDevice` type) with a
  persistent notification showing status (connected / reconnecting / HR). Start/stop from UI.
- [x] **P1.5 [AI]** Reconnect logic: on disconnect, retry with back-off (e.g. 2 s → 5 s → 15 s → 30 s
  cap), restart streams after reconnect, keep retrying indefinitely while the session is active.
- [x] **P1.6 [AI]** `ConnectionLog`: write every connect / disconnect / stream error / app start with
  timestamps; compute gaps. Diagnostics screen listing them.
- [x] **P1.7 [AI]** `RawRecorder` (dev toggle, default ON during development): per session folder
  `data/sessions/<startUtc>/` with hourly-rotated binary files for ECG, ACC, RR + `session.json`
  (device ID, firmware, settings). Document the binary format in `docs/RAW_FORMAT.md`.
  Add an "export session" action (share as zip) to get files onto the PC.
  **Amended after P1.8 (rotating-log layout, see §8 "Raw files" for the decisions):** current files
  are `ecg.bin`/`acc.bin`/`hr.bin`; finished ones are renamed `<prefix>_<firstRecordUtc to the second>.bin`;
  a killed session is resumed in the same folder; only an explicit stop ends it.
- [x] **P1.8 [AI]** Time mapping: for each connection record (sensor time, phone UTC) pairs; convert
  sample times to UTC. Detect and log large jumps.
- [x] **P1.9 [YOU]** Battery tests: one full night + one full day streaming. Note phone battery %
  used and estimate strap battery drain (Polar Flow shows strap battery level).
- [x] **P1.10 [YOU+AI]** Live screen (Compose): scrolling ECG plot (last ~5 s), current HR, connection
  status, gap count. *Good first Compose task for you with AI help.*
- [x] **P1.11 [YOU]** **Soak test: 5+ nights.** Moisten electrodes before bed. Each morning, check
  the diagnostics screen and export.
  **Done when:** < 1 % data loss per night on average, no night with the service dead for > 10 min.
- [x] **P1.12 [YOU]** If nights fail: check Nothing OS settings (Battery → app → *Unrestricted*,
  disable adaptive battery for the app), report symptoms to AI for fixes.
- [x] **P1.13 [AI]** Strap battery level in the app (asked for after P3.6): `PolarConnection.batteryPercent`
  (the SDK's pushed level on connect and on change, plus a re-read 3 s after the streams start and every
  30 min), shown on the live screen and in the notification. Last known value is kept over disconnects.
  **Done when:** you see a plausible percentage on the phone after starting a session (confirmed on a
  strap).
- [x] **P1.14 [YOU+AI]** Floating live ECG (Picture-in-Picture): when you swipe up to Home while the live
  screen is open, the app shrinks to a small window that stays on top of other apps and shows the scrolling
  ECG and the heart rate. Needs `supportsPictureInPicture` on `MainActivity`, `setAutoEnterEnabled` with a
  wide aspect ratio, and a compact variant of the live screen without buttons. No extra permission. The window
  exists only while the Activity is alive; recording is not affected either way (the foreground service owns it).
  Built (`MainActivity`: auto-enter only while the live screen is open, plus a "Floating window" button;
  `LiveScreen(pip = true)`: trace, heart rate, strap battery); tried on the phone: works.
  **Done when:** swiping home during a session leaves a movable ECG window; it shows live data and costs no
  gaps. A free-floating overlay (`SYSTEM_ALERT_WINDOW`) was considered and rejected for now: special permission,
  more restrictions.

### Phase 2 — PC analysis toolchain (≈ 3–5 days)

- [x] **P2.1 [AI]** Raw file reader in `:core-dsp` (or `:tools:cli`) + Python reader in `analysis/`.
  (`dsp/raw/RawSession.kt`: `readStream`; `analysis/polar_raw.py`: `read_session`.)
- [x] **P2.2 [AI]** `analysis/` setup: `requirements.txt` (`numpy`, `scipy`, `matplotlib`, `pandas`,
  `wfdb`), README with step-by-step setup on Windows.
- [x] **P2.3 [AI]** Script to download **MIT-BIH Arrhythmia DB**, **INCART** and **MIT-BIH Noise
  Stress Test DB** from PhysioNet, resample to 130 Hz, convert to our raw format + reference
  annotation CSV. (`analysis/fetch_physionet.py` → `data/reference/<db>/<record>/`; one lead per
  record: MLII / II.)
- [x] **P2.4 [AI]** CLI command `analyze <recording>` → `beats.csv`, `windows.csv`, `events.csv`.
  (Format: `docs/ANALYSIS_FORMAT.md`. Beats come from `QrsDetector` (P3.2); classes
  `U`, events only `GAP` until P4.)
- [x] **P2.5 [AI]** Python viewer: plot ECG with detected beats colored by class, quality shaded,
  zoomable; jump to a timestamp or event.
  (`analysis/view_ecg.py`; segment/time logic mirrored in `analysis/polar_segments.py`. Shades
  gaps and low-coverage windows now, and the `quality` column once P3.4 adds it.)
- [x] **P2.6 [AI]** Python scorer: compare detections to reference annotations (beat matching within
  ±150 ms), output sensitivity / positive predictivity per class (AAMI-style, §9).
  (`analysis/score_beats.py`, tests in `test_score_beats.py`; per-class scores need P4.)
- [x] **P2.7 [YOU]** Find out what your **existing analysis tool** can export (beat list? event list
  with timestamps? PDF only?). If it exports beats/events, AI writes an importer so it becomes
  reference annotations for your own recordings. Nothing, doesn't have any export functions, can view only in app.

### Phase 3 — Beat detection & signal quality (≈ 1–2 weeks)

Details in §7.1–7.4.

- [x] **P3.1 [AI]** Streaming filters in `:core-dsp` (IIR biquads): baseline removal / band-pass for
  display & morphology, separate narrower band-pass for QRS detection. Unit tests on synthetic sine
  inputs.
  (`dsp/filter/`: `Biquad`, `FilterCascade`, `EcgFilters` + `EcgFilterConfig`; tests in
  `FilterTest.kt`. Both chains report their group delay.)
- [x] **P3.2 [AI]** Streaming QRS detector (Pan-Tompkins style) with adaptive thresholds, refractory
  period, search-back for missed beats, automatic polarity handling.
  (`dsp/detect/QrsDetector.kt` + `QrsConfig`; tests in `QrsDetectorTest.kt`. First untuned run on
  MIT-BIH, 44 non-paced records, 5 s skipped: Se 99.5 %, +P 99.3 %. Weak spots: 108, 207, 105, 203.
  Fixed after the first real night (P3.4): 20-40 mV artifacts (strap being adjusted) inflated the beat level
  so that the detector found no beat for up to 1.5 h; now one candidate counts at most 4x the level and the
  level halves per candidate after 3 s without a beat. 11 300 -> 25 850 beats on that night, MIT-BIH unchanged.)
- [x] **P3.3 [AI]** R-peak refinement (parabolic interpolation) → sub-sample timing.
  (`detect/PeakRefine.kt`; `QrsDetector` now reports fractional sample positions. Synthetic test: mean
  timing error 0.12 ms vs 2.04 ms for whole samples. Real data will be worse, check in P3.6.)
- [x] **P3.4 [AI]** Signal Quality Index per beat and per 10 s window (§7.4), using ACC.
  - [x] Step 1, ECG only (`dsp/quality/`: `EcgBeatStream`, `SlopeBeatDetector`; tests in
    `EcgBeatStreamTest.kt`): amplitude, slope noise, >40 Hz noise, second-detector agreement. Columns
    `sqi`, `good`, ... in `beats.csv` and `goodBeats`, `quality` in `windows.csv`. Calibrated on
    MIT-BIH + NSTDB: 2.6 % of true beats flagged on MIT-BIH, 89 % of its false beats; on NSTDB 11 % /
    57 %. Scorer shows this (`TPbad%`, `FPbad%`). Template correlation waits for P4.2.
  - [x] Step 2, motion (`dsp/motion/Motion.kt`; `BeatQuality.withMotion`; tests in `MotionTest.kt`): ACC RMS
    deviation per UTC second, `motion.csv`, `motionMg` columns, a motion score (1 at <= 100 mG, 0 at >= 600 mG)
    in the beat score. Calibrated on one night and one day: in strong motion the ECG stays mostly clean and
    the strap's RR counts still agree, so motion only discards extreme cases (1.4 % of the day's beats).
- [x] **P3.5 [YOU+AI]** Evaluate on MIT-BIH @130 Hz: target **Se ≥ 99.5 %, +P ≥ 99.5 %** on clean
  records. You run the scorer; AI tunes.
  (Step 1, 2026-10-27, 44 non-paced records: Se 99.6 %, +P 99.3 % raw. Without the 8 hard records (105, 108,
  201, 203, 207, 210, 228, 232): Se 99.9 %, +P 99.98 %. The +P gap is almost all noise/flutter bursts
  (207: 329 false beats in 1541-1638 s, 108: 80 + 32 in 1670-1794 s), 89-96 % of them already flagged poor by
  the quality index; "usable" +P (good-flagged beats only) is 99.9 %. Record 228 is bigeminy: the small narrow
  normal beats were missed next to the big PVCs (135 misses). New `thresholdFraction` 0.25 -> 0.15 brings
  228 from Se 93.4 to 98.5 %, total raw Se 99.6 -> 99.8 %, +P 99.3 -> 99.1 %; own night/day unchanged
  (53 / 1 differences > 10 ms, +24 beats in 6.5 h). 0.10 gives Se 99.9 / +P 98.9. Open: agree what "clean"
  means (list of excluded records or "good-flagged beats only") and then tick this.)
  **Done (decided with the owner): "clean" = detections the quality index marks good.** `score_beats.py` now
  prints `Se(g)` and `+P(g)`: poor-flagged detections are left out of the count (hits and extras), misses stay
  misses. Not a standard MIT-BIH figure, so always read it with the raw numbers. Result (44 non-paced records,
  all, at `thresholdFraction` 0.15): raw Se 99.8 % / +P 99.1 %, **Se(g) 99.8 % / +P(g) 99.9 %** (3.0 % of true
  detections left out as poor); DS2 only: 99.8 / 100.0. Weak records, per record: 108 (53 % of its beats
  flagged poor, Se(g) 95.3), 203 (+P(g) 98.4), 207 (flutter, +P(g) 98.2), 201 (Se 98.7).
- [x] **P3.6 [YOU+AI]** Evaluate on your own nights: compare our RR intervals with H10's RR stream
  (should agree within a few ms on clean beats). Look at plots of disagreements together with AI.
  (`analysis/compare_rr.py`, tests in `test_compare_rr.py`.) Result on one night (6.6 h) and one day (3 h):
  99-99.8 % of intervals pair up; on good pairs median |difference| 0 ms, p99 2 ms, 99.6-99.9 % within 5 ms,
  also in strong motion. **Found on the way:** the H10 samples at ~130.27 Hz, not 130 (from its own
  timestamps, identical in both sessions); with sample times at 130 Hz our time axis drifted 13 s in 2 h and
  every RR was 1-2 ms long. Segment time now follows the sensor clock (`EcgSegment`, `polar_segments.py`).
  Largest remaining disagreements (25-77 ms, a few per hour) are around single beats, probably premature
  beats whose R peak the strap places differently: look at them in P4.
- [x] **P3.7 [AI]** Noise robustness on MIT-BIH NSTDB: confirm low-quality segments are flagged
  rather than producing fake beats.
  (12 records = 118 and 119 at 24, 18, 12, 6, 0, -6 dB, the first 5 s skipped, `score_beats.py data/reference/nstdb
  --skip-start 5`. At 18-24 dB nothing to flag: 1-3 false beats per record. Found: the false beats that were
  *not* flagged were tall (median 5.7 mV against 2.6 mV for true beats): noise was measured relative to the
  beat's own height, so a tall artifact looked clean. Fix in `EcgBeatStream`: noise relative to
  `min(beat height, usual height)`, usual height = median of the last 200 beats (was 20; in a noisy stretch
  the 20-beat median is inflated by the noise itself), and a beat 3-6 times the usual height loses score
  linearly (`tallAmplitudeRatio`); new test `beatsMuchTallerThanUsualAreNotGood`. Result, all 12 records:
  false beats flagged poor 61 % -> **90 %**, Se(g) 96.4 -> 96.1 %, +P(g) 92.1 -> **97.6 %**; true beats left
  out 11 % -> 19 % (they are in noise). MIT-BIH unchanged (Se(g) 99.8 / +P(g) 99.9, 3.5 % left out). Own
  night/day: good beats 98.96 -> 98.59 % / 97.23 -> 96.96 %. Remaining false beats that count as good, per
  hour of ECG: 56-258 at 12 dB or noisier (about 1-3 % of beats), 0-4 at 18 dB and cleaner; worst 119e06. The
  noisiest records (0 and -6 dB) still lose 20-30 % of their true beats to Se(g) because the noise is bigger
  than the signal. Fake V beats per hour: measure when the classifier exists (P4.5), noise should end in `Q`.)
- [x] **P3.8 [YOU+AI]** Make the reported R position stable (found in P3.6, written up in
  `docs/RR_DISAGREEMENTS.md`): in a biphasic QRS (R about as big as S) the detector sometimes marks the S
  trough instead of the R peak, 3-4 samples (25-30 ms) away, which puts a `+x, -x` error into two RR
  intervals (0.06 % of beats by day, 0.4 % at night, more around premature beats). Options and the test
  procedure are in the document. **Done when:** good pairs differing > 10 ms from the strap are rare
  (target: < 0.05 % at night), MIT-BIH scores do not drop, and polarity changes are still followed.
  (Step 1, 2026-10-27: tried a median baseline, polarity votes with hysteresis and several override values;
  table in the document. Kept `polarityOverride` 2 -> 4: > 10 ms pairs day 10 -> 1, night 102 -> 54 (0.21 %),
  MIT-BIH unchanged. New tests for a biphasic QRS and a mid-recording polarity change. Open: the night
  target; most remaining ones are one stretch around 20:00.)
  (Step 2, 2026-10-27: the 20:00 stretch is a strongly wandering baseline making R look 4x smaller than S.
  Marking the steepest slope (`steepestSlope`, off by default) gives night 54 -> 11 (0.043 %), day 1,
  MIT-BIH Se/+P unchanged, but the mark is ~2 samples after the R peak and 3 tests fail. **Owner decided to
  accept 0.21 % for now**; details and options in `docs/RR_DISAGREEMENTS.md`. Revisit with the P4.2 template.)
  (Step 3, 2026-10-27, after P4.2: the template shift corrects the displaced beats, `alignMs` in `beats.csv`:
  night 36 -> 12 of 25 227 (0.048 %, target met), day unchanged, MIT-BIH untouched. Caveat: `utcMs`/`rrMs` still
  carry the detector's marks; consumers (HRV, patterns) should add `alignMs`. **Decision (owner): leave
  `utcMs`/`rrMs` as the detector marked them; `alignMs` stays a separate column.** Details in
  `docs/RR_DISAGREEMENTS.md`, "Step 3".)

### Phase 4 — Premature beat classification (≈ 2–3 weeks)

Details in §7.5–7.6.

- [x] **P4.1 [AI]** Beat feature extraction: RR before/after, local reference RR, prematurity ratio,
  compensatory-pause ratio, correlation with normal template, QRS width estimate, amplitude/area ratios.
  (`dsp/beat/BeatFeatures.kt` (`BeatFeatureExtractor`), `BeatShape.kt`; the beat snippet comes from
  `EcgBeatStream` (`ScoredBeat.snippet`); columns in `beats.csv`, docs/ANALYSIS_FORMAT.md; tests in
  `BeatFeaturesTest.kt`. QRS width is coarse (7.7 ms per sample). `analysis/eval_features.py` shows how the
  features separate the MIT-BIH classes: AUC V vs N: corr 0.94, area ratio 0.82, prematurity 0.85, width 0.68;
  S vs N: prematurity 0.71, corr 0.68; V vs S: corr 0.88. Timing alone and shape alone are both only half
  of it, as expected: the classifier (P4.3) must combine them.)
- [x] **P4.2 [AI]** Running **normal beat template** (updated only by clean, normal-timed beats).
  (`dsp/beat/BeatTemplate.kt`: learned from 8 good, normal-timed beats (most typical beat + those that
  resemble it), updated at 5 % per beat by beats with corr >= 0.9, slides +-5 samples with sub-sample
  refinement. Safeguard: if among the last 40 good beats >= 60 % fit a second "candidate" shape and more fit
  it than the template, the template is replaced (a strap turned around, a posture change, or a template
  learned from the wrong beats: MIT-BIH 208 started on ventricular beats, V vs N AUC 0.86 -> 0.94 with this
  rule). A bigeminy or a short PVC run does not trigger it; a ventricular run of 25+ beats would, a known
  trade-off. **Side result for P3.8:** the per-beat `shift` reveals beats marked on another point of the QRS;
  `alignMs` corrects those (shift >= 2 samples from the recent median). Night RR differences > 10 ms from the
  strap: 36 -> 12 of 25 227 good pairs (0.048 %, target < 0.05 %), spread 1.30 -> 0.92 ms; day unchanged.)
- [x] **P4.3 [AI]** Rule-based classifier → `N` (normal), `S` (premature, normal shape),
  `V` (ventricular-looking), `Q` (unclassifiable / noisy). All thresholds in one config object.
  (`dsp/classify/BeatClassifier.kt`, `ClassifierConfig`; tests in `BeatClassifierTest.kt`; rules in
  docs/ANALYSIS_FORMAT.md. Thresholds chosen on MIT-BIH DS1, checked on DS2 (`score_beats.py --split`).
  Result, matched beats, poor-quality beats count as Q (a miss): **V** DS1 Se 71 % / +P 80 %, DS2 74 % / 91 %
  (80 % Se when beats called Q are left out); **S** DS1 36 % / 62 %, DS2 8 % / 26 %; **N** 94-96 % / 95-97 %
  (the rest is mostly Q: 4 % of beats are poor quality or have no template yet). F (fusion) is not a class
  we produce. S is the weak class: timing alone (no P wave at 130 Hz) and irregular rhythms; DS2 has record 232
  (1380 S beats in a slow, pausing rhythm). Findings on the way, all in the features: (1) correlation was
  hurt by half-sample misalignment of a 4-sample QRS: beats are now aligned at sub-sample precision (cubic
  interpolation): V vs N AUC 0.94 -> 0.97; (2) absolute QRS width fails for a wearer with bundle branch block
  (MIT-BIH 111): width relative to the template instead; (3) normal beats on steep baseline wander were
  called V (own night: 1015 V, clustered around 20:30 and 22:40, prematurity ~1): a fitted parabola is
  removed from beat and template before comparing: night 1015 -> 71 V; MIT-BIH V +P up; (4) S only in a
  steady rhythm (`rrSpread`) and only for an abrupt shortening (`shortening` <= 0.9, found in P4.4: a gradual
  speed-up of the rate gave runs of "S"): S +P 28 -> 62 % on DS1. Own recordings: night 0.27 % V / 0.85 % S, day 0.05 % V /
  1.6 % S, next night 0.03 % V / 2.1 % S: to be compared with the existing tool in P4.5. Known limit:
  a ventricular beat that looks like the normal one is not found by shape.)
- [x] **P4.4 [AI]** Pattern detector: couplets, triplets, runs (≥ 3 V), bigeminy, trigeminy,
  pauses > 2 s, and per-hour burden (% of beats that are V or S).
  (`dsp/pattern/Patterns.kt` (`detectPatterns`, `hourlyBurden`); tests in `PatternsTest.kt`; events in `events.csv`
  and per-hour burden in the new `burden.csv`, see docs/ANALYSIS_FORMAT.md. Definitions: couplet = exactly 2 V
  (or S) in a row, triplet 3, run 4 or more; bigeminy / trigeminy = at least 3 cycles with N in between; Q and gaps
  end a pattern; pause = more than 2 s between two *good* beats of a segment. `analysis/eval_patterns.py` counts
  the same V patterns in the MIT-BIH annotations and compares (event found = same type within 2 s):
  couplet Se 51 % / +P 61 %, triplet 23 / 26, run 29 / 18 (24 reference runs only), bigeminy 65 / 77,
  trigeminy 61 / 57. A pattern needs every one of its beats right, so these are about the beat Se (73 %) to the
  power of the length; the S patterns are not evaluated (S too weak). Own recordings: the night has 1 V couplet
  and 1 S couplet, no pauses, V burden below 1.1 % in every hour; after the `shortening` rule the false "S runs"
  of the first version (sinus speed-up, 4 runs + 10 triplets on the night) are gone.)
- [x] **P4.5 [YOU+AI]** Evaluate on MIT-BIH + INCART (AAMI classes) and on your own data vs your
  existing tool. Iterate thresholds.
  (Step 1, 2026-10-27, INCART (not used for tuning; lead II, 33 records, resampled to 130 Hz): detection raw
  Se 99.7 % / +P 98.9 %, good-quality Se(g) 99.7 % / +P(g) 99.9 %. Classes, matched beats, Q counts as a miss:
  V Se 63 % / +P 81 %, S 52 % / 59 %, N 83 % / 99 %. The N figure is low because 16 % of the true beats are
  flagged poor quality here (MIT-BIH: 3.5 %, own night: 1.5 %): the quality thresholds were calibrated on
  MIT-BIH and NSTDB, not on this lead. The existing tool the owner uses has no export (only paid images or raw
  ECG, same as ours), so a beat-by-beat comparison with it is not possible: own-data ground truth comes from
  labelling our own beats (P4.6). **Closed 2026-10-28 (owner): external data is done for now; other sources of own-data labels may come later.**)
- [x] **P4.6 [YOU]** *(done 2026-11-08: the owner has labelled many beats)* Label a set of your own beats in the review UI (P5.7) — at least a few hundred
  V/S beats and their neighbors. This is gold for tuning and for Phase 7.
  (Design of the labeling tool, with the `n s v q b ?` labels and the sampling plan: `docs/LABELING_TOOL.md`. The tool is built (`analysis/label_beats.py`, `eval_labels.py`); the labelling itself is up to you: start with `--gallery`, then the first night.)
- [x] **P4.8 [YOU+AI]** Better S detection (found 2026-10-31 by labelling the full-day recording `20261029T143124Z`; **nothing in the
  classifier is changed yet** except `sMaxSpread`: **0.05 -> 0.10 on 2026-10-31 (owner: accuracy on own data matters more than MIT-BIH precision for now)**). The owner has ideas based on the relationship of three consecutive beat
  intervals (RR before, RR after, and the one before that) and wants to check that such a relationship is not a false correlation
  before a rule is built on it (that is: measure on labelled data first, on more than one night, and against MIT-BIH/INCART).
  *What the labels showed* (2,228 labelled beats of the night; queue built with `--limit V=all,Q=all,S=500,N=300,EARLY_N=1000,GAP=100`;
  `EARLY_N` = clean N beats with prematurity < 0.85, taken out of N, see docs/LABELING_TOOL.md; numbers weighted back to the whole night):
  - **S: our 1509, the owner's about 1637.** About 156 beats we called N are S: very early (median prematurity 0.58, shortening about 0.6),
    normal shape (corr 0.975), good signal. They are N only because of the steadiness gate `rrSpread <= sMaxSpread (0.05)`: the missed ones
    have 0.05-0.08. About 44 of our S are N for the owner (16 labelled items). S Se / +P: 90 % / 97 %. The 300 random N items outside the
    early group contained no S, so most missed S are in the early group, but a few elsewhere cannot be excluded.
  - **V: our 147, the owner's about 90.** 78 of our V are N (63 of them already carry the "questionable" flag, median sqi 0, noise
    bursts about 01:00 and 03:00 UTC in sleep and during walking); confident V (`vDoubt` = 0): 63 of 80 were V, questionable V: 1 of 67.
    So V burden should count confident V, or show both (the reports have a "V questionable" column now). V Se / +P: 70 % / 45 %.
  - **Q: 269.** 181 are N for the owner (poor quality, median sqi 0.32, includes the first 12 beats before the template exists), 25 are V
    (very early, low quality), 2 S. Left as is: Q is the cautious class; about 27 ectopic beats leak through it.
  - **S+V burden hardly moves** (1.62 % automatic, 1.68 % with the owner's labels) because the extra S and the removed V cancel; per
    action it moves a lot (walking V per hour 11.5 -> 0.7, sitting 4.3 -> 1.4: that was motion noise; V is in sleep and lying down).
  *Experiment on `sMaxSpread`* (tried, not applied; one night of labels plus the reference sets; S Se / +P):

  | | 0.05 (now) | 0.08 | 0.10 |
  |---|---|---|---|
  | own night 29/30 | 90.2 / 96.9 | 98.2 / 96.4 | 99.3 / 96.3 |
  | 4 labelled nights pooled | 93.2 / 95.8 | 97.6 / 95.6 | 98.3 / 95.6 |
  | INCART | 45.2 / 45.0 | 65.7 / 47.5 | 75.6 / 48.4 |
  | MIT-BIH DS1 | 34.3 / 65.1 | 35.9 / 46.1 | 36.9 / 40.5 |
  | MIT-BIH DS2 | 7.5 / 24.8 | 10.0 / 20.1 | 10.5 / 18.4 |

  V and N hardly change. A higher limit costs S precision on MIT-BIH (irregular rhythms are what the gate guards against) and costs
  nothing on the owner's data; the three earlier nights do not change because their queues had no `EARLY_N` group and so cannot show
  missed S. Candidate: 0.08 as a middle ground. Open: (1) the three-interval idea above; (2) label an `EARLY_N` group on one more night
  (the earlier nights were labelled with the older, less sensitive version of the tool, which had no `EARLY_N` group, so they cannot show missed S)
  before deciding (the earlier nights' queues cannot be extended: `queue.csv` is never rebuilt, so this needs a new night or a new
  queue folder); (3) 0.10 is in use (0.08 was the middle ground); revisit when the new rule or the second night's labels exist, or replace the gate by the new rule; the MIT-BIH S precision cost is accepted for now; (4) a "confident V only" count in the
  summary (P5.6).
  *Second night, 2026-11-01 (`20261031T160814Z`, 8.9 h, phone build with `sMaxSpread` 0.10, queue with `EARLY_N` 319 = all of them):* S Se 97.4 % /
  +P 91.1 % (230 items labelled S); only 2 normal-called beats were S for the owner (the first night had about 156 before the change), so
  the 0.10 gate holds on a second night. V Se 78 % / +P 59 %: 18 of our V are N, 9 more are Q for the owner. Q: 47 of our Q are N, 12 of
  them the first beats of the recording (no template yet). Corrected burden 0.75 % (automatic 0.85 %), V 37 against our 57.
  *Three-interval rule, 2026-11-06 (owner's idea; built, **not yet tried on the phone**):* S also needs the interval AFTER the beat. Measured on 6
  labelled nights (829 S, 2,931 N) `rrPre/rrPost` has median 0.49 for S and 1.00 for N (AUC 0.99; INCART 0.47 / 1.01 and AUC 0.98; MIT-BIH only 0.95 / 1.01,
  AUC 0.74, because most MIT-BIH S are not early). `BeatClassifier` S rule is now: prematurity < 0.85, `shortening <= 0.85` (was 0.9), `rrPre/rrPost <= 0.75` (new, `sNextRatio`;
  no next beat = N), `rrSpread <= 0.15` (was 0.10). The shape rules (V, Q) are untouched. S Se / +P, old gate -> new rule (CLI, same data):
  own 6 nights 98.2 / 94.2 -> 97.5 / 99.2 (false S 62 -> 8, nearly all N for the owner); INCART (33 records) 83 / 60 -> 85 / 75; MIT-BIH DS1 36 / 62 (nights-era files) -> 31 / 42,
  DS2 8 / 26 -> 9 / 25 (the two MIT-BIH rows compare different generations of `data/analysis`; the simulation on identical features gave DS1 39.5 / 38.9 -> 30.9 / 38.4,
  DS2 12.5 / 19.6 -> 11.3 / 26.1). Whole nights: 20261029 S 1682 -> 1619, 20261031T16 247 -> 220. Outliers looked at: the few N with ratio < 0.8 are mostly noise (RR unreliable),
  S above 0.66 are mild real prematurity. Open: run on the phone and relabel a night to see the missed S; V is still the same timing as S, so shape alone separates them.
  *Check on all labelled data, 2026-11-08 (CLI with the three-interval rule on 10 labelled sessions, 7,230 labelled beats; `eval_labels.py --analysis-root`):* S Se 97.6 % / +P 99.1 % pooled (1,604 items labelled S); per session Se 87-100 %, +P 90-100 %. Weighted to the nights: S called N by us 32 beats (of about 3,400 S), N called S 24, V called S 18. The 17 S items we call N are mild: prematurity 0.63-0.84 (most 0.75-0.84), shortening 0.76-0.90, good signal; the 9 N we call S are mostly very early (0.3-0.4) with a low corr or low sqi. So S is no longer where the errors are: what is left is V +P 37 % and Q (1,104 weighted Q are N for the owner), both of which depend on the shape (P4.7, moved after the learned classifier). Still open: the rule is not yet checked on a phone recording, and the MIT-BIH S precision cost is accepted. Proposal: close P4.8 after one phone night shows the same numbers.
  *Long intervals / SS, 2026-11-09:* a beat after a skipped (suppressed) beat is class **SS** (owner label SS too); it adds up to S in the summary, reports and beat browser (S list). Rule (`ssLateness` 1.6, `ssLengthening` 1.5, `ssMaxNextRatio` 1.3, normal shape, steady): prematurity >= 1.6 AND interval >= 1.5 x the one before AND the next interval <= 1.3 x reference. Measured on the owner's GAP items (32 "B" = blocked early beat, 646 "N" = nothing, 10 nights, weighted): ratio alone precision 45 % at 1.7 (the N gaps are a slowing rate with a lagging reference), the three conditions 97 % / recall 99 % (tuned on the same labels). On the 10 nights (361,577 beats): 86 beats N -> SS. The beat BEFORE a long interval is no longer S (compensation > 1.35, `sMaxCompensation`; 1.25 lost 3 S the owner had labelled S, compensation 1.26-1.29). Not yet tried on the phone.
  *SS checked on beats, 2026-11-10 (night `20261109T145710Z`, owner labels from the phone; the phone build already classifies SS, so the owner mostly judged what the phone showed: recall is not measurable from these):* the rule (PC `analyze`) flags 31 SS; the owner called 29 SS, 2 N (precision 29/31 = 94 %). The 2 N: an interval 3.06 x reference (2,243 ms, probably a double skip or a real pause) and a borderline 1.60 (post/ref 1.29). Owner SS the rule calls N: one at prematurity 1.495 (just under 1.6); three more were EARLY beats (0.28-0.69) that the owner marked SS, i.e. not long intervals. The owner explained both N: a long interval after an S beat (its compensatory pause), and a drift-made false beat before the gap. Both have a SHORT interval before the long one (0.66 and 0.40 of the reference; the 32 "blocked" gaps: 0.86-1.14), so a fourth condition was added (refined at the owner's suggestion: do not compare with the short interval of an S, compare with the normal one): the interval before must be at least 0.8 x reference (`ssMinPrevRatio`, prematurity / shortening), OR it is a short one of at least 0.5 x reference and the pair (previous + this) is at least 1.3 x two reference intervals (`ssMinPairRatio`, `ssMinShortRatio`): a skip right after an S still counts, a compensatory pause (pair 0.98-1.13 in the 3 cases found on 13 sessions) does not. No skip-after-S case exists in the data yet. Gap labels unchanged (97 % / 99 %); the night now has 29 SS, all 29 called SS by the owner; 145 SS on 13 sessions.
  *Clock re-anchor after an app restart, 2026-11-09:* on the phone night `20261108T150232Z` (restart 1.5 s after the last frame) the beats after the restart were 52 ms later than in `analyze` of the same raw files: the restarted process had only the first, late frame to estimate the clock offset, while `analyze` carries the estimate. `TimeMapper.seed(ClockSeed)`: `AcquisitionService` seeds the live pipeline from the last `timemap.csv` row of a resumed session if it is under 60 s old (`clockSeedFrom`). Not changed: the times already stored. Not yet tried on the phone.
  *Strap clock, 2026-11-11:* the H10 does not implement `get/setLocalTime` (PFTP NOT_IMPLEMENTED (201), also after a firmware update; measurement in `PolarConnection.measureStrapClock`, now off). After the update the strap's timestamps were the phone's local time (offset -9 h), so the Polar app can set its clock and the stream follows. The offset drifts -25 ppm (about -90 ms/h; two long connections gave -25.1 both). The seed is therefore valid for an hour, moved on along that drift (`clockSeedFrom`, `STRAP_DRIFT_MS_PER_MS`, `SEED_MAX_AGE_MS`): error about 10 ms an hour instead of the first frame's 50 ms. Only for a resumed session. Not done: the same seed for a new session after Stop/Start (needs the newest session's timemap), and an offline straight-line fit in `analyze` (it would make the PC times differ from the phone's, which the "same as analyze" checks rely on).
  **Closed 2026-11-12 (owner).** Phone night `20261110T151034Z` (21.9 h, 107,700 beats, build with the three-interval rule and the refined SS rule): the phone's database and `analyze` of the same raw files give the same beats at the same times (offset 0), 107,531 of 107,700 classes equal (99.84 %); S (838) and SS (34) are identical beat for beat, the 169 differences are N/V/Q only. The owner's labels on the 34 SS: 28 SS, 6 N (all baseline drift where the detector missed a beat, 5 of them after a Q or V beat); over all sessions 59 SS and 6 N labelled, precision about 90 % (about 98 % if the beat before had to be class N; not done, see P7.1). Caveats: the SS thresholds were tuned on the owner's GAP labels (10 nights); recall of SS is not measured beyond that; the MIT-BIH S precision cost of the wider steadiness gate stays accepted. Left for the learned classifier (P7.1): missed detections in drift that look like SS, and P4.7.
  *Tools added on the way:* `label_beats.py --limit` and the `EARLY_N` group; `analyze --labels data/labels/<session>` writes
  `report_labelled.md` (owner's class for every labelled beat; docs/ANALYSIS_FORMAT.md); `report.md` (day report per action, P5.12).

### Phase 5 — On-device real-time pipeline, storage & UI (≈ 2 weeks)

- [x] **P5.1 [AI]** Wire `:core-dsp` into `AcquisitionService` (single ordered processing thread).
  (Built 2026-10-29, **not yet tried on the phone**. `dsp/live/LivePipeline.kt`: the beat pipeline frame by frame (segments,
  quality, motion, features, classes); `analyzeEcg` now runs a whole recording through the same class, so the PC tool and
  the phone cannot disagree. Checked: the CLI output on the 3 labelled nights + MIT-BIH 100/207/228 is cell-for-cell
  identical to before, and `LivePipelineTest` feeds frames in arrival order and gets the same beats as the batch run (also with a
  gap and without ACC). Beats come out 2-3 s late (quality looks 0.4 s ahead, the next frame fixes the time, the motion second
  must be complete, the classifier needs the next beat). App: `processing/LiveProcessor.kt` collects `PolarConnection.ecg/acc`
  on one thread (`limitedParallelism(1)`), publishes `beats` and `LiveStats`; started/stopped by `AcquisitionService`; the
  live screen shows the counts. Nothing is stored (P5.3). **Done when:** a night with the phone shows plausible counts in the
  morning (compare with `analyze` of the same session's raw files: should be near-identical), and the CPU use is small (P6.2).
  **Checked 2026-10-29 (owner):** the night
  recorded live on the phone gave exactly the `analyze` counts: done. CPU use is still to be measured in P6.2.)
- [x] **P5.2 [AI]** Replay mode: feed a recorded session through the live pipeline at N× speed —
  lets you debug UI and pipeline at your desk without wearing the strap.
  (Built 2026-10-29, **not yet tried on the phone**. `replay/ReplayPlayer.kt` reads a session folder (`readStream`), merges the
  three streams by phone time and publishes them through new `PolarConnection.replayEcg/Acc/Hr`, i.e. the flows the strap
  uses, so `LiveProcessor` and the live screen are unchanged; no recorder runs. Pauses over 3 s are shortened; speeds 1x, 10x,
  60x, max (backpressure, no frames lost). `LiveProcessor` collectors now start undispatched so that the first frames are not
  missed. Screen: **Replay** button on the start screen; sessions from the app and from `files/replay/` (adb push, see
  `docs/RAW_FORMAT.md`). **Done when:** replaying a night shows counts equal to `analyze` of the same session.
  First try (2026-10-29, night 20261028, replay not finished): phone 65 094 beats, N 64 209, S 638, V 50 (41 questionable),
  Q 197 against `analyze` 65 545, N 64 607, S 652, V 46 (38), Q 240. `cli live-check <session>` (new) feeds the pipeline in
  arrival order on the PC and gets exactly the `analyze` result (0 of 65 545 beats differ), so the logic is fine; the cause was
  the app plumbing: ECG and ACC went through two separate flows, and in a fast replay the ECG ran seconds ahead of the ACC, so
  beats were scored without motion (the 3 s "ACC stalled" fallback). Fix: both streams go through one ordered queue in
  `LiveProcessor`; a replay hands its frames over directly, in order, with back-pressure. Repeated on the phone after the fix: Beats 65 545, N 64 607, S 652, V 46 (38), Q 240, exactly `analyze`: done.)
- [ ] **P5.3 [AI]** Room database (§8), batched writes, retention policy.
  (Built 2026-10-29, **not yet tried on the phone**. `storage/`: `PolarDatabase` (Room, `polar.db`), table `beat` (key = UTC ms;
  class, quality, a few features: `BeatEntity`), `BeatDao`, `BeatWriter`. The writer subscribes to `LiveProcessor.beats` when the
  service starts and writes one transaction per 5 s or 500 beats; on stop it waits for the pipeline's last beats. Retention: `beat`
  rows older than 90 days are deleted at each start. Replay does not write. The database is excluded from cloud backup.
  Other tables of §8 (`session`, `gap`, `event`, `hrv_window`, `label`...) come with the tasks that need them; `exportSchema` is off
  and there is no migration yet (the `beat` table can be rebuilt from the raw files; before `label` is added, real migrations are
  needed). The session zip (Export button) also contains `beats.csv`: the beats saved for that session's time range, with the
  first columns named as in `analyze`'s beats.csv, for comparing with it; the database file itself is not exported (P6.3). The live screen shows "Saved in the database (last 24 h)". Replaces the short-lived `liveRuns` checkpoints in
  `session.json`. **Done when:** after a night the number of saved beats equals the live count (and `analyze`); after a kill and
  restart the earlier beats are still there.
  **Tried on the phone 2026-10-30/31 (owner):** (1) full day `20261029T143124Z`: 102 699 beats saved against 102 724 from `analyze`
  (25 normal beats missing, no restart); (2) kill and restart `20261031T100752Z` (killed at 12:12:11 UTC, resumed 18 s later) exported
  twice. Kill: the beats before the kill are in the database; the last 6 (about 5 s, the unflushed batch) are missing, as designed
  (the raw files have them). Clearing: the second export held only the 22 beats made after the first export, so the clearing works.
  After the restart the phone's beat times are all 65 ms later than `analyze`'s (38 of 38 beats; `cli live-check` on the same
  session matches `analyze` exactly, so it is something in the app; the first segment is exact). **Explained 2026-10-31:** not a bug, a
  difference in history. A segment's place on the calendar is fixed at its first frame, from `TimeMapper`'s offset estimate (phone time
  minus sensor time, the minimum over the last 60 s, because BLE only ever delays a frame). The strap's clock kept running across the
  restart (the sensor time of the first new frame is 31.1 s after the last old one, the phone clock says 31.1 s), so `analyze` never
  calls `startConnection()` and still has the old connection's minimum (offset ...463859, the best estimate); the restarted app has a
  fresh mapper and only the first frame's own offset (...463924), which is 65 ms bigger, i.e. one ordinary BLE delay. Hence every beat of
  the new segment is 65 ms later on the phone (`timemap.csv`, rows `periodic` and `start` of connection 1). RR intervals are not
  affected (the shift is constant inside a segment), and `analyze` is the more accurate of the two. The same error (the delay of the
  first frame, typically tens of ms) is in the first segment of every session, on the phone and in `analyze`. Accepted: beat times of a
  segment that starts after a restart may differ from `analyze` by about one BLE delay (up to a few hundred ms in a bad case); compare
  counts and classes, not exact times, for such segments. Not worth fixing now; a possible later fix is to correct the segment start
  once its first minute is known (offline, in `analyze`).
  **Bug found and fixed (2026-10-31):** the isolated missing beats (about one to three an hour) were `BeatWriter` dropping a beat that
  arrived at the moment a batch timed out (`withTimeoutOrNull` around a channel `receive` can lose the element); now `select` with
  `onTimeout`. `BeatWriterTest` reproduces it (56 of 60 000 lost with the old code) and passes now. The class differences in
  the 2-hour session (10 S on `analyze`, N on the phone) were the phone running the build from before `sMaxSpread` 0.10 (P4.8).
  **Start screen (2026-10-31):** after a force stop nothing records until Start is pressed (Android does not restart a force-stopped
  service; `START_STICKY` only helps when the system kills the process), and the screen looked like a fresh start. Now, if the newest
  session has no end time (and raw recording is on), the start screen says "Unfinished session from ..., last data around ...", that
  Continue adds to it and does not overwrite it, and the button reads **Continue recording** (`SessionFolders.unfinished`, read-only).
  Still to do for the tick: a night with the fixed build whose saved beats equal `analyze` ("equal" = same beats and classes; times of a segment after a restart may differ by one BLE delay, see above).)
- [x] **P5.3b [AI] Remove the clearing after export.** (Done 2026-10-31: an export now deletes nothing. Note that the zip contains the whole `polar.db`, about 70 bytes per beat, 7 MB a day, so it grows until the 90-day retention; P6.3 decides what the zip should hold.) Temporary rule (owner, 2026-10-29): while the raw files are the
  only thing that matters, **Export last session** puts `polar.db` and `beats.csv` into the zip and then deletes the exported
  beats from the database (and VACUUMs it); the button says so. Remove this (the `exportedUpTo` / `deleteBefore` / VACUUM part of
  `zipSession`, and "and clear saved beats" in `raw_export`) **before** the summary and review screens (P5.6/P5.7) or labels
  rely on the database, and before P6.3; from then on an export must never delete anything.
- [ ] **P5.4 [AI]** Ring buffer + **event clips**: for each event (V, S, couplet, run, pause…), save
  10 s before + 10 s after. Rate-limit clips (e.g. bigeminy for 1 hour shouldn't save 1800 clips —
  save the first few + one per N minutes).
  (Built 2026-11-05, **not yet tried on the phone**. `:core-dsp`: `live/EcgHistory` = the ring buffer, the last 30 minutes of ECG (about
  1 MB) kept per gap-free segment with the segment's own `SegmentClock`, so a beat's time and the sample under it are the same clock
  (checked: the marker of a beat lies on the R peak of the clip, `EventRecorderTest`); the live pipeline owns it (`pipeline.history`),
  nothing changes in the beats. `event/LiveEventDetector` runs the existing `detectPatterns` on the last 1 200 beats (so phone and
  `analyze` cannot disagree) and reports an event once, **when it is over** (4 beats after its last beat; a couplet may still become a
  triplet). Longer than the window (a bigeminy of an hour) comes out in pieces, never doubled. `event/ClipPolicy`: per event type the
  first 3 clips in an hour, then one per 10 minutes, at most 200 clips a day; every event is listed, an event without a clip has an empty
  `clipFile`. `event/EventRecorder` joins the two: the clip (10 s before the start to 10 s after the end, the event part at most 20 s)
  is **cut later**, when the beats have passed its end, because the ECG after the event has not arrived when it is final.
  `event/ClipFormat`: the file (`docs/RAW_FORMAT.md`, "Event clips"): ECG in µV **and the beats with their classes**, so a clip still
  has its markers after the `beat` rows are pruned at 90 days (P5.7 reads it with `ClipFormat.decode`). `cli clips <session>`: the same
  chain on a recording, writes `events.csv` and the clip files and compares the events with `analyze` (tried on a synthetic session: the
  same 5 pauses, 3 clips, the 4th and 5th held back by the limit; real nights not tried, there was no recording at hand).
  App: Room **version 3**, table `event` (`EventEntity`, `EventDao`, `MIGRATION_2_3`, checked against the exported
  `app/schemas/.../3.json`, which is now committed); `EventWriter` saves the row, then `files/clips/<id>.bin` (temporary name, then
  moved; never overwrites), then writes the name into the row; `LiveProcessor.events` is the flow, the service starts and finishes the
  writer like the beat writer; replay does not write. Export (zip) now also holds `events.csv` and the session's `clips/`.
  Not done: **pruning of old clips** (all kept for now, at most 2.4 MB a day), the clips in the backup (P6.3), a count of events on the live screen,
  GAP events (they come from `analyze` only). **Done when:** after a night with the phone, `events.csv` in the exported zip lists
  the same events as `cli clips` / `analyze` of the same session (same type and start; `analyze` may show a few more at the very end of a
  stretch), every event in the first hour of a type has a clip that opens (`cli`/P5.7), and the clips of a bigeminy night are few, not hundreds.)
- [x] **P5.5 [AI]** HRV computation over 5-minute windows on clean NN intervals (§7.7).
  (Built 2026-10-31 in `:core-dsp` `dsp/hrv/Hrv.kt`, tests `HrvTest.kt`; `analyze` writes `hrv.csv`; `report.md` has an RMSSD column and a
  median-HRV line, columns in docs/ANALYSIS_FORMAT.md. NN interval = two consecutive beats, both class N with a good signal (rescued
  beats are **not** used: decided, their R position under motion is less certain), same segment, 300-2000 ms, within 20 % of the NN before
  it; so no interval touches an S, V or Q beat. Per UTC-aligned 5-minute window: mean HR, SDNN, RMSSD, pNN50 and, with a Lomb-Scargle
  periodogram on the uneven beat times (checked on synthetic oscillations: the band holds amplitude²/2), LF (0.04-0.15 Hz), HF
  (0.15-0.40 Hz), LF/HF; `coverage` = share of the window covered by NN intervals, `valid` = at least 70 % (spectrum only for those).
  The H10's own RR stream is not used (§7.3 alignment not built); ECG RR only. On the full day `20261029T143124Z`: 254 of 262 windows
  valid; median RMSSD 24.7 ms, SDNN 54.7 ms, LF/HF 3.3; by action RMSSD sleeping 26.7, sitting 25.6, walking 17.2, bicycle 13.5, HR the
  other way, as expected. Not done here: storing HRV on the phone (`hrv_window` table) and showing it: P5.6 (summary screen) needs it;
  the "night-time RMSSD" number needs a sleep/wake rule (later). HRV from ECG RR at 130 Hz has about 1 ms resolution, fine for RMSSD of
  this size (about 25 ms), but not for a very low-variability recording.
  Update 2026-11-08: an interval must also fit the recent rhythm (the beat's prematurity 0.8-1.25): a skipped beat made a double interval,
  accepted when no NN came right before it (38 bpm at night, and a bad value in HRV); checked on 169 865 stored beats.)
- [x] **P5.6 [YOU+AI]** Summary screen: today / last night / last 24 h — beats, V and S burden per
  hour (bar chart), longest run, HR min/avg/max, HRV trend, data coverage.
  (Built 2026-10-31, **not yet tried on the phone**. Long-term tables from §8, database version 2 with a real migration
  (`storage/Migrations.kt`, checked against the exported schema `app/schemas/` by `MigrationsTest`): `minute_summary` (one row per
  UTC minute: beats by class, questionable V, HR min/mean/max from NN intervals, coverage, motion) and `hrv_window` (the rows of
  `hrv.csv`), kept "forever" while `beat` is pruned after 90 days. `:core-dsp` `dsp/summary/Summary.kt` builds them beat by beat
  (`SummaryBuilder`, the same code in `analyze`, which writes `minutes.csv`, so phone and PC can be compared), `RangeSummary.kt` sums a
  range up (tested). `BeatWriter` feeds the builder from the live beats and writes finished minutes and windows in the same coroutine; a
  normal stop saves the minute and window still open, a kill loses the open one (as the unflushed beats); after Stop and Start within
  one minute or window the fuller row wins. `summary/SummaryScreen.kt` (button **Summary** on the start screen): ranges Last 24 h /
  Today / Last night (22:00-08:00 local), beats and S/V burden, questionable V, HR min/mean/max, median RMSSD and SDNN, share of the
  period recorded, bar charts of S and V burden and of RMSSD per hour. **The owner's labels win over the automatic class** (`loadSummary` applies the newest label per beat to the minute counts with `applyOwnerLabels`, `dsp/summary/OwnerLabels.kt`; "?" and undone keep the automatic class; beats already pruned cannot be corrected). **Not done:** the longest run (needs the `event` table, P5.4),
  burden per action on the phone, a chart style the owner has looked at. **Done when:** after a recorded day the screen shows
  numbers that match `report.md` / `minutes.csv` of the same session (counts exactly, HR and burden to rounding), also for "Last 24 h"
  after more than one session.)
  Update 2026-11-08: heart rate on the screen is the lowest / mean / highest per-minute average (single intervals can carry detector
  glitches); the hourly HR chart is a candlestick (body: lowest to highest minute average of the hour, wick: slowest to fastest
  interval, tick: mean); value grids on all charts; a Compare screen (today / yesterday up to the same time of day, or the last 24 h
  / the 24 h before) with a table of changes and hour-by-hour lines. Rows already stored keep their old single-interval extremes.
- [ ] **P5.7 [YOU+AI]** Event list + **review screen**: ECG clip viewer with beat markers and class
  labels; tap a beat to relabel (N/S/V/noise). Labels stored separately from automatic classes:
  a relabel never changes `beat.cls`; it appends a row to `label` (history kept, newest wins), and the screen shows
  the automatic class next to the owner's label (rule in §8).
  (Part 1, label storage, built 2026-11-07, **not yet tried on the phone**: Room version 4 adds the append-only `label` table (`LabelEntity`, `LabelDao`:
  insert only, no update/delete; newest row = highest id wins; no foreign key to `beat`, which is pruned after 90 days). Labels are the PC tool's:
  N, S, V, Q, "?" (unsure), "" (undone). Pure rules in `:core-dsp` (`dsp/annotations/LabelHistory.kt`, same result as `parseOwnerLabels`).
  Migration 3->4 is checked against `4.json` by `MigrationsTest`.
  Part 2, event list and clip viewer, built 2026-11-07, **not yet tried on the phone**: an "Events" button on the first screen opens the list (newest first, from the
  `event` table); a tap opens the review screen (`events/ReviewScreen.kt`): the saved clip as a strip you swipe sideways (110 dp per second), the automatic class above every
  beat, your label below it (blue); tap a beat, then N / S / V / Q / ? / Undo adds a `label` row (history shown). Pure helpers `nearestBeat`, `eventTitle` in `:core-dsp`.
  Part 3, browse of beats near a time, built 2026-11-07, **not yet tried on the phone**: "Browse beats" on the event list opens a day view (arrows for the previous/next day; it
  starts on the day of the newest saved beat) with chips S / Early N / V / Q and "Unlabelled only"; rows show the local time, the class, the prematurity and your label (up to
  3 000 a day). "Early N" = class N, good signal, prematurity below the S gate (0.85): the group that may really be S. A tap cuts +-10 s of ECG **from the raw files**
  (`events/RawWindowLoader.kt`; `:core-dsp` `event/RawWindow.kt`: `ecgFilesFor` picks the files, `cutWindow` cuts inside the gap-free stretch, never across a hole, tested). **It reads the session from its first file**, not only the hour of the beat: found on the real night `20261105T201459Z` (2026-11-07), where reading only the last two hourly files put the ECG 1.63 s away from the saved beat markers. The sample clock of a stretch starts at the stretch's first frame and the strap's clock drifts against the phone's (about 25 ppm), so a later start gives a different time axis than the one the beats were timed on. Reading from the start gives beat markers 41 ms (+-3) from the R spikes on all 25 beats of the check; the cost on the PC was 0.65 s for 18 hours (37 MB), not yet timed on the phone
  and shows it in the same strip and label buttons as an event (`ClipReviewBody`, shared with the event review). It only works while the raw files are on the phone; the
  screen says so otherwise. Not done: jump to an exact time of day (only day + scrolling), previous/next beat buttons in the window.
  Accept / Cancel in the beat window, 2026-11-07, **not yet tried on the phone** (owner's request: they mark only what is off, not every beat): in the browse window the
  N/S/V/Q/?/Undo buttons only **stage** marks (orange, "not saved yet"; they survive a rotation); nothing is written until **Accept**, which saves the marks and confirms
  every other unlabelled beat of the strip (the whole 20 s) as its **automatic class** with the note `accepted` (rule `labelsToSave` in `:core-dsp`, tested: beats that already have
  a label, also "?", are never touched; an undone beat counts as unlabelled). **Cancel** and the system Back save nothing. Accepted beats are ordinary label rows, so the list
  shows them as "ok S" and "Unlabelled only" hides them, and `analyze --labels` counts them as labels that agree with our class. Note for the evaluation: an accepted N is a
  claim that the owner looked at it; an unreviewed beat is not one. The event review (P5.7 part 2) still saves every press at once.
  Browse list and strip, same day (owner's requests, **not yet tried on the phone**): the list keeps its **scroll position**, the class and day and the "Unlabelled only"
  box when a beat is opened and closed (they live in `EventsRoute`; the list is drawn only after beats and labels have loaded, because a LazyColumn with no items drops its
  position), and starts at the top again when the class or day changes. **Intervals**: the strip shows the RR in ms between every two beats (second row above the trace),
  the details of a selected beat give the interval before and after it (`neighbourIntervals`), and list rows show the beat's RR and its "early" value.
  Part 4, export, built 2026-11-07, **not yet tried on the phone**: the session zip holds `labels.csv` in the PC tool's format (`item,utcMs,kind,label,labeledAtUtc,note,bumpUtcMs`;
  one row per label press in the order of writing, item = "B"+beat time, last row wins; `labelsCsv` in `:core-dsp`, tested to read back with `parseOwnerLabels`). It holds the labels of
  the beats in the session's time range. To use it: copy it to `data/labels/<session>/labels.csv`, then `analyze <session> --labels data/labels/<session>`. If you also label the
  same session with the PC tool, merge by hand; the two files are not combined automatically.)
  Accelerometer in the beat window (owner's request, 2026-11-16, to tell motion artifacts from real V beats; **not yet tried on the phone**):
  a band under the ECG strip shows how much the strap moved, per ACC sample: the distance of the acceleration vector from its average
  over +-0.5 s (gravity and posture cancel; `AccWindow.movementMg` in `:core-dsp` `dsp/motion/AccWindow.kt`), on a square-root scale up
  to 400 mG with dashed lines at 10 mG (still) and 100 mG (`motionOkMg`, where the signal score starts to drop), faint beat lines through
  it; the details of a selected beat show the motion the quality used (`beat.motionMg`). The ACC is placed on the **ECG's own time line
  through the strap's clock** (both streams carry the H10's timestamps: `cutWindowAnchored` gives the stretch's anchor, `cutAccWindow`
  places each sample, spacing from the next frame's strap time rather than the nominal 50 Hz), so it lines up with the beat markers
  without reading the ACC from the session's start; only the hourly ACC files around the window are read (`accFilesFor`). Tests in
  `AccWindowTest.kt`. The event review reads it from the raw files after the clip is shown (event clips hold no ACC); without the raw
  files the screen says there is no accelerometer data. Open check on a real recording: `MotionStream` times ACC samples with the
  nominal rate inside a gap-free run; if the strap's real ACC rate differs from 50 Hz and frames count as contiguous, the per-second
  motion of the quality could drift away from the beats over a long run (compare `motionMg` of the beats with this band).
- [ ] **P5.8 [AI]** Settings: raw recording toggle, ACC rate, classifier sensitivity presets,
  optional alerts (off by default), data export (CSV) and delete.
- [x] **P5.10 [YOU+AI]** **Actions and events** (idea from the owner, 2026-10-29: see why the per-hour numbers change, e.g. during a
  workout or in the middle of the day). Design agreed in outline, details to settle when building:
  - *Two kinds.* **Action** = a state with a duration (walking, running, sitting, eating, sleeping...): starts when pressed, ends when
    the next action starts, on "no action", or on the session's Stop. **Event** = a moment (dizzy, stress, palpitations...): a time and
    an optional note.
  - *Buttons.* "Action" and "Event" on both the live screen and the main screen. **The time is taken at the press**, then the picker
    opens, so choosing slowly does not shift the time; backing out of the picker records nothing. The picker lists the available
    types (most recently used first, a few presets to start with) and has a "new type" button; long-press a type to rename or hide it
    (hidden, never deleted: old records keep their name). Events can get a one-line note.
  - *Mistakes.* A record can be corrected ("it was 10 min ago", wrong type) but, like labels (§8), the original press time and type are
    kept: corrections are new rows, the newest wins.
  - *Storage.* These are human input and cannot be rebuilt from the raw ECG, so the **source of truth is an append-only file in the
    session folder** (`annotations.jsonl`, one line per press/correction, JST shown but UTC stored; layout to be added to
    `docs/RAW_FORMAT.md`), so it travels with the export and survives clearing the database; the database tables (`activity_type`,
    `activity`, `event`) are an index of it, rebuilt from the files if needed.
  - (Built 2026-10-29, **not yet tried on the phone**. `annotations/`: `AnnotationRecords` (line format, newest-wins fold, current
    action), `AnnotationTypes` (picker names: presets, "New", hide, most recent first; `annotation_types.json`), `AnnotationStore`
    (append to the open session's `annotations.jsonl` with fsync), `AnnotationScreen` (the picker; `AnnotationBar` = the two buttons +
    "Now: Walking since 14:05", on the live screen and the main screen; disabled when no session is being recorded). The session zip
    contains the file because it zips the whole folder; format in `docs/RAW_FORMAT.md`. Unit tests in `AnnotationsTest`. **Not done
    yet:** a screen to correct a record (the store can: `AnnotationStore.correct`), renaming a name, the database index
    (`activity`/`event` tables; P5.11 needs it), and an open action is only closed in the data by reading (it ends at the next
    action or the session's `endUtc`).)
  - **Known limitations of the first version (owner tests it from 2026-10-29 night):**
    - Marks need a running session with raw recording on; otherwise the buttons are disabled (nothing is written anywhere else).
    - A wrong mark cannot be corrected on the phone yet (no screen). Workaround: mark the right one now; the wrong one stays in the
      file and, if it is an action, the next action simply ends it. Do not edit `annotations.jsonl` by hand.
    - No rename of a name (hide it and add a new one); hiding is per phone, not per session.
    - Marks are not in the database yet, so the phone shows only "Now: ..."; bands and markers on screens come with P5.11.
    - Tapping a name records the time of the *button press*, not of the tap on the name; backing out records nothing.
    - If the app is killed between the press and the choice, the press is lost (nothing was written).
    - An action that is still running at a kill continues after the restart (same session); it ends only by the next mark.
  - **Done when:** a day of use shows correct bands and markers, an action left open at a kill is closed at the next Stop, and the export
    zip contains the annotations.
- [x] **P5.6 closed 2026-11-12 (owner: "enough for the summary screen").** Added after the first build: a calendar button (pick any day with
  data) and a Compare screen (two days, or Today / 24h); the hour labels of the charts sit under their own bars; a tap on a chart
  opens it **full screen in landscape**, where **pinch zooms** (bar width 1 h, 30, 15, 10, 5 min; least 30 min on the screen), a drag
  scrolls inside the recorded time and a double tap shows it all (`HourChart`/`FullScreenChart`, `bucketsOf` in `:core-dsp`).
  Not done: the longest run, burden per action on the phone.
- [x] **P5.10 closed 2026-11-12 (owner).** Actions and events are drawn on the full-screen chart in two rows (`MarkRows`): actions as
  regions in two alternating colours with a line at each start and end and the icon in the middle, events as an icon on a line. Each name
  has an emoji (presets, or chosen when a name is added; long press a name in the picker to change it; stored per phone in
  `annotation_types.json`). A tap on a mark in the rows opens `EditMarkDialog`: other name, time (steps of 10 s to 5 min), note, icon,
  or **delete**; corrections and deletions are new lines in `annotations.jsonl` (`"deleted":true`, `docs/RAW_FORMAT.md`), also for finished
  sessions. Not done: undo of a delete, a check of the time against the session's start and end.
- [ ] **P5.11 [AI]** Show actions and events on the phone: bands (actions) and markers (events) on the review screen's timeline and in
  the event list; the summary (P5.6) gets "per action" figures (mean HR, V/S per hour, HRV).
- [x] **P5.12 [AI]** Desktop: `analyze` reads `annotations.jsonl` and writes `activities.csv`, an `action` column in `windows.csv`, and a
  per-action summary (time spent, mean HR, V/S burden per hour, HRV); which of the viewers/plots get action bands is decided after the
  first week of data (candidates: the hourly burden plot, the beat viewer, the labelling tool as context).
  **Known limitations:** the last action ends at the end of the analysed data (not at the session's `endUtc`); an action change is
  accurate to about 10 s (a window belongs to the action at its middle); S/V rates use usable windows only, so an action with little
  usable time has noisy rates (look at `usableMin` before trusting `vPerHour`); an event's before/after figures are plain means
  over 5 min and say nothing about cause; no HRV per action until P5.5; marks outside the recording's time range are ignored;
  `analyze` of an old session without `annotations.jsonl` writes the `action` column empty.
  (Built 2026-10-29. `:core-dsp` `dsp/annotations/` (`Marks.kt`: reads the log, spans; `ActionStats.kt`: per-action summary from usable
  windows only, event context = heart rate and S+V beats 5 min before/after); `analyze` writes `activities.csv`, `action_summary.csv`
  and the `action` column of `windows.csv` (`docs/ANALYSIS_FORMAT.md`); the console prints a short table. Tested with unit tests
  and on a real night with made-up marks. **Open:** HRV per action (needs P5.5); which viewers get action bands (decide after the
  first week of data); the plots in `analysis/` do not use the new files yet.)
- [ ] **P5.13 [AI]** **Bicycle rides** (owner, 2026-11-24: rides often for exercise). Main screen button "Bicycle" -> `BikeScreen`: big Start/Stop,
  heart rate, ECG trace, and during a ride time, distance and speed (GPS, no map). **Start** keeps the screen on (`MainActivity` sets
  `FLAG_KEEP_SCREEN_ON` while the ride is active, on any screen), starts the recording service if it is not running, and sets the
  action to **Bicycle**; **Stop** sets it to **Walking** and saves the ride. Both marks go to the session's `annotations.jsonl` like
  the Action button (time = the press); if no session is recorded the ride is still saved, with `actionMarked: false`.
  - *Separate database* `workouts.db` (`WorkoutDatabase`, table `workout`: `id`, `startUtcMs`, `endUtcMs`, `type`, `data`), apart from
    `polar.db`. `type` = "bicycle"; `data` is **free-form JSON text** so new figures or workout types need no migration. Written now:
    `distanceM`, `avgHr`, `maxHr`, `gps`, `actionMarked`, `updatedUtcMs`. The row is inserted at Start and updated every 15 s, so a
    killed app leaves the ride without an end time (the list shows "interrupted"). A ride is not resumed after a kill.
  - *Distance:* `DistanceTracker` in `:core-dsp` (`dsp/workout/WorkoutStats.kt`, tests in `WorkoutStatsTest`): fixes worse than 25 m,
    jumps above 30 m/s and standing-still jitter are ignored; straight lines between fixes (never longer than the real path).
  - **Known limitations:** GPS only counts while the app is on the screen (no location foreground service; the screen is kept on for
    this reason); location permission asked at the first Start (refused = ride saved without distance); no screen to browse or edit
    old rides yet (the bicycle screen lists the last 5); `app/schemas/.../WorkoutDatabase/1.json` appears on the first build: commit it.
  - **Built 2026-11-24, not yet compiled or tried on the phone.** **Done when:** a real ride gives a plausible distance (compare with a
    map app), the screen stayed on, the session shows Bicycle then Walking, and the row is in `workouts.db`.
- [ ] **P5.14 [AI]** **Export an ECG strip as a picture** (owner, 2026-11-30). Main screen button "Export ECG picture" -> `ExportStripScreen`:
  pick a local day and "from" / "to" times (minute precision, at most 5 minutes, checked by `checkStripRange` in `dsp/event/EcgStrip.kt`),
  Create, preview, Share (Android share sheet, PNG through the existing FileProvider `exports/`). The ECG is cut from the raw files
  (`loadRawWindow`, centre of the range), so a range inside a hole of the recording or without raw files says "No ECG". `StripImage.kt`
  draws ECG paper (25 mm/s, 10 mm/mV, 4 px/mm), rows of 30 s (a 5-minute strip = 10 rows, 3000 px wide), baseline = row median; no beat
  marks yet. **Built 2026-11-30, not compiled (the cloud container could not download Gradle dependencies) and not tried on the phone;
  `EcgStripTest` not run either.** **Done when:** a 5-minute range of a real recording gives a readable picture that can be shared.
- [ ] **P5.9 [YOU]** 1–2 weeks of daily use; keep a short note of anything wrong or annoying.

### Phase 6 — Hardening (ongoing)

- [ ] **P6.1 [AI]** Crash safety: service restarts after crash, resumes session, logs the gap.
- [ ] **P6.2 [AI]** Performance check: CPU time per minute of ECG on the phone, memory, DB size per day.
- [ ] **P6.3 [AI]** Backup/export of the database to a user-chosen folder.
- [ ] **P6.4 [AI]** Unit-test coverage for `:core-dsp` with golden files (a recording + expected
  `beats.csv`; any algorithm change shows a diff).

### Phase 7 — Optional: learned classifier

Only if rules plateau (e.g. S beats or noise misclassified too often).
**Started 2026-11-17 (owner):** the rules plateaued; the owner cannot label PVC/PAC/noise reliably, so a model
trained on expert-labelled databases is the way forward. Finding that day (session 20261116T140043Z): the 50
most confident rule V beats are early (~500 ms) but the pause after them is not compensatory
((coupling + post) / 2·pre = 0.88 on average, 1 of 50 ≥ 0.95), more typical of PACs than PVCs — to be rechecked
with the model.

- [ ] **P7.1 [AI]** PyTorch 1D-CNN trained **only on expert-labelled public databases**.
  Decided with the owner 2026-11-17: the owner's own labels are **not** ground truth (the owner cannot reliably tell
  PVC from PAC from noise, and no doctor-labelled Holter is available), so no fine-tuning on them; they may be used
  only as a sanity check. Consequence: accuracy on the owner's H10 cannot be measured directly, only on held-out
  database patients plus the label-free checks of P7.1d.
  - [x] **P7.1a** Dataset builder `analysis/build_dataset.py` → `data/dataset/`: every lead of every record
    (H10's lead matches none, so the model must be lead-agnostic), resampled to 130 Hz, µV, filtered with the app's
    causal morphology chain (0.5–40 Hz, `EcgFilters`), beat positions shifted by its group delay (1 sample); AAMI classes
    N/S/V/F/Q; RR context per beat; split **by patient** (MIT-BIH: de Chazal DS1 = train/val, DS2 = test; paced records
    102/104/107/217 left out; INCART by the `# patient N` header line, 75 records / 32 patients). NSTDB `bw`/`em`/`ma`
    stored as noise for augmentation and a "not a beat" class. Signals are stored continuous, windows are cut at
    training time (`cut_window`). The split lives only in `manifest.csv`.
    Done when: the builder runs on MIT-BIH + INCART + NSTDB, has unit tests, prints per-split class counts.
    (Done 2026-11-17. A random patient split gave validation only 21 S beats (S sits in few patients; INCART
    patient 15 has 1127 of 1960), so the split of non-standard pools is a seeded search over whole-patient splits
    closest to the target shares of N, S, V and patients (INCART 60/15/25 %, MIT-BIH DS1 80/20 % train/val).
    Result, beats: train 36 patients, N 124,345 / S 1,968 / V 14,978 / F 523; val 10 patients, 33,382 / 484 /
    2,915 / 108; test 30 patients, 86,069 / 2,289 / 9,127 / 391. ×leads = 1.29 M / 0.35 M / 0.68 M windows; 284 MB.
    Known caveat: MIT-BIH 201 (DS1) and 202 (DS2) are the same patient, kept for comparability with the literature.)
  - [ ] **P7.1b** More data closer to the H10: MIT-BIH Supraventricular Arrhythmia DB (`svdb`, many PACs, for S vs V);
    look at Icentia11k (≈11k patients, single-lead chest patch, N/S/V labels; very large — check size/licence first).
    (2026-11-17: svdb done — `fetch_physionet.py --db svdb` (now with retry rounds), 78 records / patients, 2 leads,
    128 Hz; in the dataset: S 3,074 test / 7,167 train / 1,957 val. Whole dataset now train 82 patients, N 220,637 /
    S 9,135 / V 20,719; val 22, 59,120 / 2,441 / 4,502; test 50, 126,376 / 5,363 / 11,742.)
    Icentia11k: **possible, deferred** (owner, 2026-11-18). Its authors share it openly for training detection
    models, but it is probably hundreds of GB; check the size against free disk space first (C: had 634 GB free on
    2026-11-18). Not needed to start P7.1c.
  - [ ] **P7.1c** Model: input ≈ 3 s of ECG (previous beat, beat, next beat) + RR features; classes N/S/V(+F)/noise;
    training-time augmentation: random polarity flip, amplitude scale, NSTDB noise, baseline wander.
    Done when: patient-split test figures (Se/+P per class) are reported next to the rule-based ones.
    (2026-11-18: `analysis/train_beats.py` written (`train` / `evaluate`), 13 offline tests. Classes N/S/V/X,
    X = "not a beat": training ECG with strong NSTDB noise, centred on the steepest point between two real beats,
    with the RR features the app would compute for that false beat. F and Q left out. 384-sample window
    (≈ 3 s), per-window median/99th-percentile scaling, 5 RR features, class-balanced batches (40/20/20/20 %),
    polarity flip, ±2 sample jitter, mild noise on beats; NSTDB noise split in time (70 % train). Model 471k
    parameters. Smoke test (2 short epochs, CPU): val Se N 97 / S 51 / V 92 / X 98 %. CPU speed ≈ 0.6 s per batch
    of 256 → a full run (20 × 200k windows) ≈ 3 h; the PC has a GTX 1650 Ti, a CUDA build of PyTorch would cut that.)
    (2026-11-18, first full run `data/models/20261118-220745` (GPU, torch 2.14.1+cu132, 27 min, best = epoch 7).
    Validation mean Se swung 86–91 % between epochs (S 56–79 %): the validation set has few S patients, so the
    pick of epoch 7 is partly luck. Test split, primary lead, Se / +P %:
    | db | N | S | V |
    |---|---|---|---|
    | INCART (lead II) | 99.2 / 99.8 | 88.1 / 46.1 | 95.9 / 99.3 |
    | MIT-BIH DS2 (MLII) | 92.8 / 97.9 | 22.6 / 11.1 | 91.4 / 82.5 |
    | svdb (ECG1) | 93.8 / 99.2 | 84.8 / 44.6 | 62.3 / 81.0 |
    | all | 95.3 / 98.9 | 63.8 / 32.8 | 87.2 / 90.7 |
    Rules on INCART lead II for comparison (P4.5 step 1, Q counted as a miss): V 63 / 81, S 52 / 59, N 83 / 99.
    Not-a-beat windows (test part of NSTDB noise): 99.7 % called X; real beats called X: 0.05 %.
    Where it fails: MIT-BIH 232 (1,367 of 1,382 S missed: that patient's S beats are not early, the rhythm is
    mostly S) and N called S in irregular rhythms (213: 1,814, 219 (AF): 640, 222 (flutter/AF): 391, svdb 867/866/876).
    svdb V called S in 866/841/842 (375/241/49). Next ideas: longer RR history so the model can recognise an
    irregular rhythm (AF) instead of calling every beat S; steadier model selection (average of epochs or a
    bigger validation set); then run it on own nights (P7.1d).)
  - [ ] **P7.1d** Label-free checks on own nights: deliberate-artifact recording (tense chest, deep breath, swallow,
    cough, press strap, with written times) must come out as noise; model V should mostly be early with a compensatory
    pause, model S should mostly reset the rhythm; detections where the H10's own RR shows no beat are reviewed;
    known case 2026-11-17 06:44:40.894 JST = noise, 06:44:41.117 = N (session 20261116T140043Z).
    (2026-11-18, first look with `analysis/classify_session.py` (model 20261118-220745 on session
    20261116T140043Z, all 30,346 app beats → `data/model-out/`): app N → model N 99.9 %; app V (76) → model
    V 28 / S 33 / N 14; app Q (160) → X 48 / N 73 / V 34. Known cases: 40.894 → X (0.98) ✓, 49.408 (app V) → N ✓,
    **41.117 → X (0.95) ✗**: a real beat right after a false detection was never in training.
    The 50 most confident app V are **one shape family** (early, small up then deep down, opposite to the normal
    beats (shape corr −0.37 vs normal 0.96), larger T after); the model splits them S 29 / V 21 (mean pS 0.57,
    pV 0.39): undecided. Pause after them non-compensatory for both model classes (median 0.87–0.90).
    The 34 app Q → model V are wavy noise with no QRS (app sqi ≈ 0; 14 at the start of the night, 23:09 JST):
    training had noise only on top of real ECG. For model v2: (1) beats after a false detection (short rr_pre,
    noise before the beat) must stay beats; (2) more varied X: noise alone, strong slow waves, contact loss;
    (3) longer RR history (AF); (4) steadier model selection.)
  Cases for the learned classifier (owner, 2026-11-11): a beat the detector MISSED in baseline drift leaves a long interval that the rules call SS (6 of 65 labelled SS were N, 5 of them after a Q or V; the clean one is 2026-11-11 21:09:35 JST, `utcMs` 1794398975850, a beat exactly in the middle of the gap). Rules cannot tell it from a suppressed beat without looking at the ECG inside the gap (template search in the gap); the model can be given the gap's signal.
  - [ ] **P7.1e [AI] Model v2 — NEXT STEP** (agreed with the owner 2026-11-18/19; to be trained on the owner's
    other PC with an RTX 4070 Ti, setup in `docs/ML_SETUP.md`). Changes:
    1. A real beat right after a false detection must stay a beat: augment beat examples with a short fake
       `rr_pre` (as if noise was detected before it) and strong noise before the beat (fixes 06:44:41.117 → X).
    2. More varied X ("not a beat"): noise alone without ECG, strong slow waves (`bw`, large), contact loss
       (signal attenuated + noise), large-amplitude noise (fixes the 34 wavy-noise app Q called V at 23:09 JST).
    3. ~~Longer RR history so AF is not called S beat by beat~~ — dropped with the S class (see below);
       AF / flutter is now a question for the rules (an early N in irregular rhythm is not a PAC).
    4. Steadier model selection: several seeds and/or average of the last epochs (SWA); validation S swung 56–79 %.
       **Done 2026-11-20:** `--seeds` (one model per seed in `seed<k>/`, `evaluate` prints each + mean ± sd of the
       key figures) and `model.pt` = weights averaged over the last 5 epochs (SWA, every 50 steps, batch-norm
       re-measured); `best_epoch.pt` kept. Run `20261120-230114` (N/V/X, 5 seeds, 9 min), test split, averaged vs
       best epoch, mean ± sd: V Se 92.9 ± 0.6 vs 90.3 ± 1.8, V +P 93.6 ± 1.0 vs 94.2 ± 3.9, PAC→V 328 ± 45 vs
       266 ± 67, N→V 420 ± 126 vs 410 ± 471, noise X 99.83 vs 99.60 %. Same level, spread 2–4× smaller.
       The single run `20261120-185445` (V Se 93.4, +P 95.6) was on the lucky side. **Rule for comparing changes:**
       5 seeds, a change counts if it moves a figure by more than about 2 sd (V Se ~1 point, V +P ~2, PAC→V ~90).
       Ensemble (mean of the 5 seeds' probabilities): V Se 92.9, V +P 95.1, PAC→V 263, N→V 302. The 5 seeds agree
       on 98.6 % of test beats with 0.5 % errors there; the 1.4 % they disagree on hold 31 % errors, so
       **seed disagreement is a good check for the review**.
    **Order agreed with the owner (2026-11-20): item 4 → the review of own nights (several checks, owner decides,
    see below) → items 1 and 2**, so that items 1 and 2 can learn from the real cases the review finds.
    **Review tool (2026-11-20): `analysis/review_night.py`** (build / next / status; checks app, model with all seeds,
    timing + pause, shape vs nearby normal beats, H10 strap RR, motion; the owner decides on the phone via
    `polarecg://beat`, decisions read back from the phone's `label` table, only rows after the first build).
    First night `20261119T151402Z` (33,217 beats): queue of 100 (12 per disagreement group, 4 per agreed class).
    Owner's first impression: most disagreements are hard — clusters of detections that cannot all be beats, and
    stretches where the app **skipped visible beats** (no marker at all). So crowded stretches (≥ 3 impossibly short
    intervals within 3 s) and missed-beat stretches (a long interval of ours the strap does not have) are now left
    out and only counted: 25 crowded (2.5 min) and 10 missed-beat stretches on that night. Missed beats are a
    **detector** problem (not the classifier's); note for later. Status at the pause: 5 queue beats decided
    (owner: Q, V, Q, N, Q, all called V by the model), queue rebuilt after the change (decisions kept).
    To resume: `py analysis/review_night.py next data/sessions/20261119T151402Z` (phone on USB);
    `next --skip` leaves out a beat that cannot be judged; `status` shows decisions against the checks.
    5. Parallel batch making (worker processes / prefetch): batch making on one CPU core (0.06 s per batch)
       is now as slow as the GPU step on the GTX 1650 Ti (0.06 s); on a 4070 Ti it would be the whole cost.
       Estimate: 20-epoch run 27 min now → ~13–15 min on the 1650 Ti, ~4–7 min on the 4070 Ti with it.
       **Done 2026-11-20:** `BatchStream` + `DataLoader` worker processes (`--workers`, default up to 6, each loads
       the training set itself, ≈ 280 MB). On the 4070 Ti PC (24 cores): one batch 16 ms on one core, GPU step 6 ms;
       with 6 workers an epoch takes 5 s (GPU-bound), a full 20-epoch run with v1 settings **113 s** (was 27 min).
       That run (`20261120-182941`, v1 code) showed the S swing of item 4 again: val S 51–81 % between epochs.
    6. Keep the phone constraints of P7.2 (only basic layers; preprocessing reproducible in Kotlin).
    **Decision 2026-11-20 (owner): the model has no S class.** On one chest lead a PAC differs from a normal beat
    mostly by being early, which the rules already see; the model's job is N / V / X (noise) on everything.
    Database S beats are kept as **N examples** (so "early" alone is not V); the app calls an early model-N an S.
    Classes `N, V, X`; batch mix by true kind N 40 % / S 10 % / V 25 % / X 25 %; selection = mean Se over N (S beats
    counted in N), V, X; reports keep rows N/S/V/X so PACs called V stay visible. Old 4-class runs still load.
    First N/V/X run `20261120-185445` (code of item 5, no other v2 change), test split, all three databases vs v1:
    V Se 87.2 → **93.4 %**, V +P 90.7 → **95.6 %**, PAC → V 755 → **345**, N → not N 4.7 % → **0.1 %**, noise windows
    99.7 % X (same). Weak spot: svdb V Se 77.9 % (574 V called N). Validation score now 91.6–95.4 between epochs
    (v1 code: 83–92). Own night 20261116T140043Z: app N → N 100 %; app V (76) → N 55 / V 20 / X 1; app Q (160) →
    N 90 / V 23 / X 47; 40.894 → X (0.95) ✓, 41.117 → X ✗ (item 1 not done yet). The app-V family that v1 split
    S/V (early ≈ 0.55, pause after ≈ 1.15, flipped shape) is now split N/V: **owner to judge whether these are PVCs**
    (e.g. `polarecg://beat/1794842709115` model N 0.97, `…/1794854893271` model V 0.94, `…/1794848846446` 50/50).
    Owner's reading (2026-11-20): S, V, V (the third looks the same as the second; details and why the model was
    unsure in `docs/READING_BEATS.md` §7): the family holds both PACs and PVCs; the model misses small flipped PVCs.
    **Decision 2026-11-20 (owner): the old own labels (`data/labels/*`, P4.6 onwards, about 9,800 beats) are not
    trusted** and are not used to train or test the model. Instead: several independent checks per beat, and the
    owner makes the final decision on the beats where they disagree.
    Done when: test-split table (N/V/X) and the own-night checks (P7.1d) are reported next to model v1
    (`20261118-220745`), and 06:44:40.894 = X, 06:44:41.117 = N.
- [ ] **P7.2 [AI]** Export to TFLite / ONNX, run in `:app` (model input prepared by `:core-dsp`).
  The model must run **on the phone** (owner, 2026-11-19); the PC only trains it. Requirements found so far:
  - Size/speed: v1 (width 32) = 471k parameters, 1.9 MB float32, 39 M multiply-adds per beat, 2.3 ms per beat on
    one PC core → estimated 5–15 ms per beat on a phone core ≈ 1 % of a core live, a few CPU minutes per night.
    Width 16: 123k parameters, 10 M multiply-adds, 1.3 ms on a PC core. int8 quantisation possible if needed.
  - Only basic layers (Conv1d, BatchNorm, ReLU, MaxPool, mean, Linear, concat): supported by ONNX Runtime
    Android and LiteRT (TFLite). Export PyTorch → ONNX (needs `pip install onnx onnxruntime`, not installed yet).
  - Preprocessing in Kotlin (`:core-dsp`, no Android imports): app morphology filter (exists), window of
    `PRE`/`POST` samples around the beat + filter delay, median / 99th-percentile scaling, RR features exactly as
    `train_beats.rr_features`. Only the inference runtime is an Android/JVM library (separate module).
  - Parity test: Python and Kotlin must give the same windows, features and outputs on saved examples (golden
    files, as P6.4); ONNX Runtime also runs on a desktop JVM, so `:tools:cli` can check it on the PC.
  - Live delay: the model uses 1.48 s after the beat and `rr_post`, so a beat's class is known about one beat late.
- [ ] **P7.3 [YOU+AI]** Compare with rule-based on held-out nights; keep rules as fallback.

- [ ] **P4.7 [AI]** *(moved here 2026-11-08 by the owner: no rule-based solution; wait for the learned classifier, P7.1-P7.3, and see whether it fixes this)* Baseline drift makes the shape rules call normal beats V. Found by labelling (P4.6, first night,
  2026-10-28): of our 71 V, 37 were normal beats on a drifting baseline (V +P 39 %), all fired by `corr` < 0.5 /
  `areaRatio` > 2, with normal timing, width and height. Decision with the owner: **do not change the V rules or
  filter the drift out of the signal** (the V rule is right in most cases; filtering could bend real shapes, and
  on-time V beats exist in MIT-BIH/INCART: an "only early" gate would cost 7-11 points of V Se there, whose labels
  are partly unjudgeable on one lead anyway). Instead: new feature `driftRatio` and flag `vDoubt` = a V resting only
  on the drift-sensitive rules while `driftRatio` > 0.15 ("questionable V", still counted as V, listed for review).
  On the first night: 37 of 71 V are questionable; of those the owner called 30 N, 5 Q, 2 V; of the other 29, 22 V,
  7 N, 5 Q (confident V: precision 39 % -> 76 %). Threshold chosen on that one night, so **to be checked on the second
  night** before the number is trusted. Not done yet: V patterns (couplets, runs) still count questionable Vs;
  the Q rule (28 of 50 sampled Q were normal: motion score and slope score veto clean beats) is the next item.
  Step 2 (2026-10-28, from reviewing night 2): (a) V by `areaRatio` > 2 now also needs `corr` < 0.9 (7 same-shape beats
  at one stretch, a stale template, were V; all N for the owner); (b) an early beat (prematurity < 0.85) with
  `corr` < 0.72 is V, not S (on both nights, early beats on a flat baseline in the 0.45-0.72 zone: 33+ V, 13 S, 4 N
  for the owner; before they were S); (c) `vDoubt` also covers a V that is on time (47 of 49 such were N for the owner).
  Result on the two labelled nights (V among the owner's N/V labels): confident V 86 % / 89 %, questionable V 11 % / 22 %;
  V Se 58 -> 100 % and 70 -> 80 %, S +P 86 -> 93 % and 93 -> 94 %. MIT-BIH/INCART (simulated from the stored features,
  the Kotlin run was not repeated there): V Se +2.8 / +3.2 / +2.4 points, V +P -1.5 / -5.4 / +0.2. Remaining disagreement:
  early, different-looking beats the owner calls S where we say V (5 and 12 items): V vs S for such beats is where the
  owner is unsure too.
  Step 3 (same day): Q rescue. Of 100 sampled Q the owner called 65 N, 4 S, 1 V and 30 Q (motion >= 100 mG and
  `slopeRatio` > 0.04 veto clean beats via `sqi`). A poor beat with `corr` >= 0.9, both detectors agreeing, slope <= 0.15 and
  hf <= 0.05 is now classified (`qRescue` = 1; `good` unchanged). Owner's Q beats that were normal: 52 % recovered, 8 %
  of real Q came along; MIT-BIH true beats lost to poor quality 3.5 -> 2.7 %, INCART 16.0 -> 11.5 %, noise detections
  caught as before (MIT 93.0 -> 92.9 %, INCART 89.8, NSTDB 89.7). Disagreements with the owner's labels, nights 1 / 2:
  85 -> 74 and 63 -> 41. Open: the Q beats left (motion), windows/HRV still count rescued beats as poor.
  Step 4 (2026-10-28, from the third labelled night, 20261028, 11.8 h): on that night all 19 sampled V were N (8) or Q (11),
  none V. (a) An on-time V (prematurity >= 0.85) is now questionable even when wide and dissimilar: that exemption let
  15 such beats through on the three nights, none of them V for the owner (8 N, 7 Q); on time, 0 of 15 unflagged and 2 of
  52 flagged were V. (b) `rescueCorr` 0.9 -> 0.75: the owner's N beats lost to motion (350-875 mG) had a correlation of
  0.7-0.89; sample of poor beats with both detectors agreeing and low noise: 23 N / 2 Q at >= 0.75 (0 at >= 0.9). MIT-BIH
  (non-paced) N Se +0.3, V +P -1.0; NSTDB V +P -2.4; detection and noise flagging unchanged. (c) V pattern events say
  "k questionable" in `detail` (still reported). Disagreements with the owner's labels, nights 1 / 2 / 3: 74 -> 67, 41 -> 36,
  23 -> 16. Confident V: 91 % / 95 % V among N/V (nights 1 / 2; night 3 had no confident V with a label). (d) Window `quality` counts rescued beats as usable
  (`goodBeats` stays strictly good, for HRV to decide): unusable windows 18 -> 7, 24 -> 2, 290 -> 0 of 4252 (the motion
  stretches of night 3). Open: HRV (P5.5) decides whether rescued beats give NN intervals (their R position under motion is
  less reliable; default: no); V burden stays "between v - vDoubt and v"; a "confident only" count of V events for the
  summary/alerts (P5.6).

### Phase 8 — Google Drive sync between the owner's phones (not started)

Decided with the owner 2026-12-01. Goal: a **Sync** button that makes a second Android phone show the same recordings and
labels. The PC is out of scope (ADB, as today). Design decisions:

- **One writer at a time.** The two phones never record at the same time, so there is one `sessions/` tree on Drive and no
  per-device layout. Session folders are named by their start time, so raw files cannot clash.
- **Downloads only from ended sessions** (a half-copied open session would look abandoned to the recorder, which would write a
  "recovered" `session.json` into it); `session.json` is fetched first. **Uploads:** only finished files move. Sync skips the live files of an open session (`ecg.bin`, `acc.bin`, `hr.bin`, `session.json`
  without `endUtc`, ...). Finished timestamped files are immutable: copy a file if the other side lacks it, skip it if it is
  there (a size check catches an interrupted upload). Sync never overwrites or deletes anything.
- **The Room database file is never synced.** Beats and summaries are derived: the receiving phone rebuilds them from the raw files
  with `:core-dsp`. Labels are the one thing that cannot be rebuilt, so they travel as an **append-only log**.
- **Label merge.** Each phone uploads its own new label rows and inserts the other's (a row is identified by `beatUtcMs`,
  `createdAtUtcMs`, device id). The current label of a beat is the newest row. If the two phones gave a beat **different**
  labels, the merge adds one "undone" row (`""`): the beat is unmarked and the owner labels it again. The sync result says
  how many beats were unmarked. Needs both phones' clocks to be roughly right.
- **Manual only (owner, 2026-12-01).** Nothing syncs by itself: no periodic or background job. A **Sync** button runs one sync while
  the app is open, and shows progress and the result (copied / skipped / unmarked / mismatched). It takes the place of the "Export last
  session" button on the connection panel.
- **Google side.** Sign-in with the owner's Google account, Drive REST API, scope `drive.file` (the app sees only files it
  created). Both phones must be signed with the **same key** (same OAuth client). Uploads run from the button, in a coroutine that survives rotation (and keeps the screen on while syncing); an interrupted sync is simply repeated.
- **Privacy.** This reverses "no cloud": it is opt-in, the owner's own account, and the live database is never uploaded.

- [ ] **P8.1 [OWNER+AI]** Google Cloud project + OAuth client (Android, package + signing key SHA-1 of both phones); one signing
  key for both phones. Update `CLAUDE.md` ("no cloud") and §8 privacy. *Done when:* a test app call lists the app's Drive folder
  on both phones.
- [x] **P8.2 [AI]** Sync plan in `:core-dsp` (pure Kotlin): given the local and the Drive listing (name, size, finished or not),
  decide what to upload/download; skips live files, never overwrites. *Done when:* unit tests cover open session, finished
  session, partial upload, file on both sides.
  *Built 2026-12-01:* `dsp/sync/SyncPlan.kt` (`planSync`), tests in `SyncPlanTest`. A file on both sides with different sizes is reported
  as a mismatch, never copied; the Drive client (P8.3) must make copies all-or-nothing (temp name, then rename). A downloaded open
  session has hourly files but no `session.json` until the owner stops it: check that the recorder's resume logic ignores such folders.
- [ ] **P8.3 [AI]** Drive client in `:app` (auth, list, resumable upload, download) + **Sync** button (replaces "Export last session") with a
  status line (counts, errors). *Done when:* a night's recording appears on the second phone after pressing Sync on the first and
  then on the second.
  *Built 2026-12-02, compiled, NOT tried on a phone yet* (needs the Google sign-in): `app/.../sync/` = `DriveClient` (Drive v3 over `HttpURLConnection`,
  resumable uploads, folder `PolarECG`), `DriveSync.runDriveSync` (plan, upload, download via `.tmp` + rename), `SyncPanel` (the button and status;
  Google authorization with `drive.file`). `INTERNET` permission added. Labels are not synced yet (P8.4b); the zip export code is still there, unused.
- [x] **P8.4 [AI]** Label merge in `:core-dsp` (`dsp/sync/LabelMerge.kt`, `mergeLabels`, tests in `LabelMergeTest`). *Built 2026-12-01.* Rows travel as
  `SyncLabel(deviceId, beatUtcMs, label, note, createdAtUtcMs, knownMs)`; `knownMs` = newest `createdAtUtcMs` of the other phone's rows the
  writer had imported when it wrote the row. A later change that knew the other label wins; two labels that did not know each other and
  differ unmark the beat. The merge never edits old rows: it appends the other phone's new rows plus, where needed, a "sync" resolution
  row, so the app's "last row (highest id) is current" rule keeps working. Repeating a sync adds nothing.
- [ ] **P8.4b [AI]** App side of the label merge: Room migration 4 -> 5 (`label` gets `deviceId` and `knownMs`; existing rows get this phone's id and 0),
  a stored device id and the "imported up to" watermark (written into `knownMs` of every new label row), label log export/import as a
  file on Drive (one file per phone, rows only appended), the sync message "N beats had conflicting labels and were unmarked".
  *Done when:* two phones label the same beat, sync, and both show the same current label (unmarked if they conflicted).
  *Built 2026-12-03, NOT tried on phones yet:* `app/.../sync/LabelSync.kt`. Own rows keep `deviceId` "" in the table (no stored
  watermark: `knownMs` = newest imported row). Each sync with new own rows uploads a new file `labels_<phone>_<lastRowId>.json`
  (nothing on Drive is overwritten). Imported labels snap to the local beat within 100 ms. Labels run after the rebuild.
  *Tried 2026-12 on both phones:* labels reached the second device (94,042 rows, every current label on a beat). **Still to test:**
  a label made on the second device arriving on the first, and a conflicting pair ending up unmarked on both.
- [ ] **P8.6 [AI]** Rebuilt beats must be classed like the live ones. Found on the owner's two devices: day totals agree (within
  25 beats, 21 Nov - 3 Dec), but some beats the tablet (rebuilt) calls S or V have another class on the phone (live), so they were
  never in its review lists and show up unlabelled: about 130 S, 45 confident V, 140 questionable V on the shared dates. (Many more
  unlabelled S/V are the same class and unlabelled on both; dates before 5 Nov exist only as rebuilt beats on the tablet.) Many
  beat times also differ by a few to ~65 ms. Cause unknown; guess: app restarts / clock seed / template history in the live run
  against one pass in the rebuild. First step: replay one affected session on the PC and find where the two diverge. Fallback
  (changes the "only recordings and labels are synced" decision, ask the owner): sync the beat results.
  *Done when:* a rebuilt night has the same beat classes as on the recording phone, or the remaining differences are explained.
  Side note, to look at separately: both databases hold about 3,100 beats less than 200 ms after the previous one.
- [ ] **P8.5 [AI]** Rebuild beats and summaries from downloaded raw files on the phone (the `:core-dsp` pipeline over the files).
  *Done when:* the second phone shows the same beat counts for a downloaded night as the first.
  *Built 2026-12-03, NOT tried on a phone yet:* `dsp/live/SessionRebuild.kt` (files read one at a time through the live pipeline),
  `app/.../sync/Rebuild.kt` (runs after a complete sync for sessions with new files or without minute rows). Counts can differ a
  little from the recording phone, which ran live (restarts, clock seed).

---

## 7. Algorithms in detail

Numbers below are **starting points**; all must live in a config object and be tuned on data.

### 7.1 Filtering (streaming, causal)

- **Display / morphology signal:** high-pass ≈ 0.5 Hz (removes breathing baseline wander) +
  low-pass ≈ 40 Hz. Notch for 50 Hz is usually unnecessary (H10 is battery powered, close to body)
  — add only if mains noise appears in data.
- **Detection signal:** band-pass ≈ 5–20 Hz (keeps QRS energy, suppresses P/T waves and baseline).
- Implement as cascaded biquad IIR sections (cheap, streaming). Record the group delay so beat times
  can be corrected back to the original signal.

### 7.2 QRS detection (Pan-Tompkins family)

1. Detection signal → derivative → square → moving-window integration (~150 ms ≈ 20 samples).
2. Adaptive thresholds from running estimates of signal peaks vs noise peaks.
3. **Refractory period** ~200 ms; for a candidate 200–360 ms after the previous beat, require a
   steep slope (rejects T-waves).
4. **Search-back:** if no beat found within ~1.66 × average RR, re-search with a lower threshold.
5. **Polarity:** locate R as the max |amplitude| in the morphology signal near the detection; learn
   dominant polarity during the first ~30 s and per template.
6. **Refinement:** fit a parabola through the peak sample and its neighbors → sub-sample R time.
   Reduces timing error from ±3.8 ms to roughly 1–2 ms on clean beats.

### 7.3 Using the H10 RR stream

H10 sends RR intervals ~once per second **without per-beat timestamps**. To pair them with our
ECG-detected beats we align the two RR sequences (match patterns of consecutive intervals). Where
alignment is confident, HRV uses H10 RR values; otherwise it falls back to our refined ECG RR.
Disagreement between the two is also a useful quality signal. *(This alignment is a known tricky
part — if it turns out unreliable, refined ECG RR alone is acceptable for HRV.)*

### 7.4 Signal Quality Index (SQI)

Per beat, combine into a score 0–1:
- **Template correlation** with the current normal template (low for noise *and* for real PVCs —
  so not used alone).
- **Two-detector agreement (bSQI):** run a second, differently built detector; beats both agree on
  are trustworthy.
- **Amplitude sanity:** flat line (contact lost), clipping, huge spikes.
- **High-frequency noise ratio:** energy above ~40 Hz vs QRS band.
- **Motion:** ACC magnitude variance in the surrounding second.

Per 10 s window: fraction of good beats. Windows below a threshold are marked **unusable** and
excluded from burden and HRV (but counted in "coverage").

### 7.5 Beat features

For beat *i* with intervals `RRpre = t[i] - t[i-1]`, `RRpost = t[i+1] - t[i]`:
- `RRref` = median of the last ~8–10 **normal** RR intervals.
- `prematurity = RRpre / RRref` (< 1 = early).
- `compensation = (RRpre + RRpost) / (2 · RRref)` (≈ 1 → full compensatory pause, typical for PVC;
  clearly < 1 → non-compensatory, typical for PAC).
- `corr` = correlation of the beat (≈ −250 ms … +400 ms) with the normal template.
- `qrsWidth` estimate (onset/offset by slope threshold on morphology signal) — at 130 Hz this is
  coarse (±8 ms), so used together with other features, not alone.
- Amplitude ratio and QRS area ratio vs template; polarity flip flag.

### 7.6 Classification rules (v1)

Background, known algorithms (Lipponen–Tarvainen, Tsipouras, OSEA, de Chazal) and why timing alone
is not enough: `docs/PVC_DETECTION_NOTES.md`.

```
if beat SQI low                                         → Q
else if shape abnormal (corr < ~0.80 or wide QRS or polarity flip)
                                                         → V   (early or not: interpolated/late PVCs exist)
else if prematurity < ~0.85                              → S
else                                                     → N
```
- Only `N` beats with good SQI update the template and `RRref`.
- If many consecutive beats are "abnormal shape", the *template* may be wrong (e.g. posture changed
  the QRS shape, or rate-dependent changes): re-learn template rather than reporting a V-storm.
  This is a key safeguard — posture changes during the night alter chest-lead morphology.
- Patterns from the class sequence: couplet = VV, triplet = VVV, run = ≥3 V,
  bigeminy = ≥3 cycles of N V, trigeminy = ≥3 cycles of N N V; same for S. Pause = RR > 2 s.

### 7.7 HRV

- Build **NN series**: intervals where both beats are `N` with good SQI; drop intervals adjacent to
  any S/V/Q beat; drop physiologically impossible values (< 300 ms or > 2000 ms) and jumps > 20 %
  from the previous NN.
- Per 5-minute window: mean HR, **RMSSD**, **SDNN**, **pNN50**; frequency domain **LF**
  (0.04–0.15 Hz), **HF** (0.15–0.40 Hz), LF/HF via **Lomb-Scargle** (works on uneven spacing, no
  interpolation needed).
- Store `coverage` (fraction of the window that produced valid NN intervals). Hide or grey out
  windows with coverage < ~70 %.
- Most meaningful daily number: **night-time RMSSD** and resting HR (later, once sleep/wake exists).

---

## 8. Data model and storage

### Raw files (development; optional later)

`data/sessions/<startUtc>/` — rotating-log layout (exact layout in `docs/RAW_FORMAT.md`,
task P1.7). Per frame: phone UTC ms, sensor timestamp, sample count, samples. ≈ 30–50 MB/day.

**Decisions (made with the owner while building P1.8; keep unless there is a reason to change):**

1. **Rotating logs.** The file being written has no timestamp (`ecg.bin`, `acc.bin`, `hr.bin`,
   `session.json`, `timemap.csv`). Finished files are renamed `<prefix>_<yyyyMMdd'T'HHmmss'Z'>.bin`
   by the phone time of their **first record**, to the second. Rotation: every UTC hour, on stop,
   on recovery. The timestamp can always be re-derived from the file content, so a kill loses
   nothing about naming.
2. **Never delete, never overwrite.** If a target name is taken, append a counter (`_1`, `_2`)
   and retry. Files with only a header are kept and marked `_empty`; unreadable ones `_invalid`
   (time from last-modified), so that "this happened" stays visible.
3. **One session = one folder with all its data, across kills.** `session.json` has `endUtc` null
   until a proper stop. Restart after a kill (automatic or manual start) **resumes** the same
   session: leftovers are archived, an `interruptions` entry is added.
4. **Only the user's Stop ends a session** (button or notification action) and writes `endUtc`.
   The next Start is then a brand-new session. Android destroying the service is *not* a stop.
5. **`session.json` keeps its name** (one per folder; the folder name carries the start time) and is
   written atomically (temp file + move). Sessions closed by recovery get `"recovered": true`.
6. **Export = the whole newest session folder**, so a night with kills still comes out as one zip.
7. `timemap.csv` is not rotated (≈ 1 row/min); its connection numbers continue across a resume.

Not decided / open: resume has no age limit (a session killed days ago is still resumed by the
next start); the gap between `lastDataUtc` and `resumedUtc` is only in `session.json`, not yet in
the Diagnostics screen.

### Database (Room / SQLite)

| Table | Key columns | Rows/day (approx) | Retention |
|---|---|---|---|
| `session` | id, start, end, deviceId, firmware, settings JSON | 1–2 | forever |
| `gap` | sessionId, start, end, reason | few–dozens | forever |
| `beat` | time (UTC µs), rrPre, cls (N/S/V/Q), sqi, corr | ~100 000 | e.g. 90 days |
| `minute_summary` | minute, beats, hrMean, hrMin, hrMax, nS, nV, nQ, coverage, accActivity | 1 440 | forever |
| `hrv_window` | start (5 min), meanHr, rmssd, sdnn, pnn50, lf, hf, coverage | 288 | forever |
| `event` | id, start, end, type (V, S, couplet, run, bigeminy, pause…), beatCount, detail, clipFile | varies | forever (clips may be pruned) |
| `label` | beatTime, userClass, note, createdAt | as you label | forever |

**Labels never touch the automatic result (decided with the owner, 2026-10-29).** The `beat.cls` written by the pipeline is
never changed by a relabel: the original automatic value must always be there to compare with, to measure the classifier and
to tune it. The owner's marks live only in `label`, as an **append-only history**: a changed mind or a corrected mistake adds
a new row (`beatTime`, `userClass`, `note`, `createdAt`) and never overwrites or deletes the earlier one; the current label of
a beat is its newest row. Screens show the automatic class and the owner's label side by side. The same holds for exports
(CSV): both columns, plus the history. Labels are the one thing that cannot be rebuilt from the raw files, so `label` needs real
migrations and must be part of the backup (P6.3).

Clips: `files/clips/<eventId>.bin` (20 s × 130 Hz ≈ 10 KB each, plus the beats; format in `docs/RAW_FORMAT.md`).

**Privacy:** data stays in app-private storage. Exports only on explicit user action; the optional Drive sync (Phase 8) uploads only to the owner's own account, never the live database. Consider
disabling Android auto-backup to the cloud for the DB (`backup_rules.xml`) since it's health data.

---

## 9. Validation strategy

| What | Reference | Metric | Target (initial) |
|---|---|---|---|
| Beat detection | MIT-BIH @130 Hz | Sensitivity, +Predictivity | ≥ 99.5 % / ≥ 99.5 % |
| Beat timing | H10 RR stream (own data) | median abs RR diff | < 5 ms on clean beats |
| V detection | MIT-BIH + INCART (AAMI "V") | Se, +P | ≥ 90 % / ≥ 90 % |
| S detection | MIT-BIH + INCART (AAMI "S") | Se, +P | ≥ 60–70 % (hard at 130 Hz, one lead) |
| V/S burden | Your existing tool, same sessions | hourly burden difference | within a few % absolute |
| Noise handling | MIT-BIH NSTDB | fake V per hour at low SNR | as low as possible; noise → Q |
| Reliability | Your nights | data loss | < 1 % per night |

Important rules:
- **Never tune on the same records you report scores on.** Split MIT-BIH records into a tuning set
  and a test set (the standard "DS1 / DS2" split by de Chazal et al. is a good choice).
- Your own data matters more than public scores. When results disagree with your existing tool,
  look at the ECG clip yourself — either one can be wrong.

---

## 10. Later / maybe

- **Sleep/wake detection** from ACC + HR (actigraphy) — cheap and fairly reliable; enables
  "night-time HRV" and "PVCs asleep vs awake".
- **Sleep stages** — deliberately dropped. Proper staging needs EEG (brain signals); libraries like
  YASA work only with EEG. From heart rate + movement, any model (including commercial wearables)
  gives only moderate accuracy for deep/REM.
- **Breathing rate** from chest ACC / ECG-derived respiration.
- **AF screening** from RR irregularity.
- Home-screen widget with live HR and today's burden.
- Learned classifier (Phase 7).

---

## 11. Glossary

| Term | Meaning |
|---|---|
| **ECG** | Electrocardiogram — electrical activity of the heart. |
| **QRS / R-peak** | The tall spike of each heartbeat; R is its peak. Used to locate beats. |
| **RR interval** | Time between two consecutive R-peaks (ms). |
| **NN interval** | RR interval between two *normal* beats — what HRV is computed on. |
| **PVC / V** | Premature Ventricular Contraction — early beat from the ventricles; wide, odd-shaped QRS. |
| **PAC / S** | Premature Atrial (supraventricular) Contraction — early beat with normal-shaped QRS. |
| **Compensatory pause** | Longer-than-normal interval after a premature beat. |
| **Couplet / triplet / run** | 2 / 3 / ≥3 premature beats in a row. |
| **Bigeminy / trigeminy** | Every 2nd / 3rd beat is premature, repeating. |
| **Burden** | % of all beats that are premature (V or S). |
| **HRV** | Heart Rate Variability — variation between beats; reflects autonomic nervous system. |
| **RMSSD / SDNN / pNN50** | Common HRV measures (short-term variability / overall variability / % of successive differences > 50 ms). |
| **LF / HF** | Low / high frequency power of HRV; HF relates to breathing (vagal). |
| **SQI** | Signal Quality Index — how trustworthy a beat / segment is. |
| **Template** | Running average of your normal beat shape, used to spot abnormal beats. |
| **Causal filter** | Filter that only uses past samples — needed for real time. |
| **AAMI EC57** | Standard for evaluating arrhythmia detectors; classes N, S, V, F, Q. |
| **MIT-BIH / INCART / NSTDB** | Public annotated ECG databases on PhysioNet. |
| **Foreground service** | Android component that keeps running in background with a visible notification. |
| **PMD** | Polar Measurement Data — Polar's BLE service for raw ECG/ACC streaming. |
