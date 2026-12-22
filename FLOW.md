# AutoTune flow maps (3.0.0)

How a tuning session flows and how you move around the app, drawn from the code. Update this file whenever a Tune step, a pinned action or a link between screens changes (see CLAUDE.md). Code names in brackets point at where each decision lives.

## Process map: one tuning session

```mermaid
flowchart TD
  K(["Tune key, or New test on Tests"]) -->|"equipment used before, measured by the phone:<br/>straight to the sound screen, 'car · as last time', Change"| S
  K --> EQP{"1 Set up, screen 1: What are you tuning?<br/>four picture keys: Car, Home theatre or soundbar,<br/>PC speakers, Other speakers<br/>(a key picks and moves on)"}
  EQP -->|"Home theatre or PC speakers"| CQ{"screen 2: Is AutoTune on the TV / the PC?<br/>two equal picture keys, nothing pinned<br/>(companionQuestion; skipped once remembered with it)"}
  EQP -.->|"TV or PC remembered with AutoTune: Connect at once<br/>(Back from Connect shows the question)"| HTP
  CQ -->|"Yes, AutoTune is on it"| NC["screen: Name it (Advanced only)<br/>equipment name (optional), test name"]
  CQ -->|"Yes, in Simple: connects at once"| HTP
  NC -->|"Connect to AutoTune on the TV or PC<br/>(a new home theatre with these names, made once it connects)"| HTP(["Home theatre page<br/>(see the navigation map)"])
  CQ -->|"No: Use this phone only"| NM
  EQP -->|"Car or Other speakers"| NM["screen: Name it (Advanced only; Simple names the test after the equipment: Car, Car 2)<br/>equipment name (optional), test name"]
  NM -->|"Next"| S
  EQP -.->|"Simple: straight on"| S
  HTP -.->|"Back: the Set up screen it came from, answers kept"| CQ["screen: Play the test sound (a draft)<br/>route named for the equipment, output, Test sound<br/>target only in Advanced (Simple: Harman car / Home theatre)<br/>warns when the phone EQ may not reach it<br/>key off while it plays on the phone's own speaker<br/>open test and EQ untouched"]
  S -->|"Back"| H(["Tune screen: Continue still there"])
  MEM["remembered per output: equipment, route<br/>; for every output: the last equipment,<br/>and a TV or PC that answered with AutoTune"] -.-> EQP
  CT(["Continue: Tune screen, results, Tests ⋮"]) --> RA{"Saved place still valid?<br/>(resumeAt)"}
  RA -->|"yes"| E
  RA -->|"no: by run count"| E
  S -->|"key: Measure the stock system (without mic access: Allow the mic and measure, measures once allowed)<br/>EQ off, new test (tuneSetup)"| M0[["Measuring screen<br/>checks, spots 1..n; the next spot starts after a 5 s countdown (Pause)"]]
  M0 -->|"failed: Try again (an EQ check: the check), Check the level<br/>(causes in order: output, beeps, cut off, clipping,<br/>background, then timing: Bluetooth only; sweepTiming)"| M0
  M0 -->|"closed, stopped or failed: Close; Back asks first when a spot is measured<br/>(returnAfterMeasuring, measureBack); the test, tune and EQ from before are back (putBack)"| S
  M0 -->|"failed: Ask AI why"| AI[["AI review"]]
  M1 -->|"closed, stopped or failed: back where it started"| E
  M0 -->|"saved"| Q{"Stock reading suspicious?<br/>(analyzeStock)"}
  Q -->|"yes (far off, too weak, clipped, timing moved): Measure the stock again"| M0
  Q -->|"no, or Use this reading anyway"| E["3 Refine (opens on the new suggestion, offerSuggestion)<br/>stock summary, suggested EQ<br/>How do you want to apply it? the recommended way pinned with its fact,<br/>the others listed (equipment first on a known bypass output)<br/>Back: the Tune screen, test kept"]
  E -->|"Use the phone's EQ and measure"| M1
  E -->|"Preview in the app and measure"| M1
  E -->|"Set it on the head unit / home theatre / PC / speaker; a PC saves the EQ files; It's set, measure"| M1[["4 Verify: measuring screen"]]
  M1 -->|"saved"| R["5 Result<br/>summary, graph, one move"]
  R --> N{"recommendNext"}
  N -->|"REFINE: Apply the new suggested EQ"| RG{"Way already chosen on a phone route?<br/>(refineGoesStraightToMeasure)"}
  RG -->|"yes: apply and measure"| M1
  RG -->|"no"| E
  N -->|"CHECK_EQ, phone route"| EC["EQ check: EQ off, EQ on"]
  EC --> V{"Verdict (judgeEqCheck)"}
  V -->|"arrives: REPEAT, Measure again"| M1
  V -->|"nothing: SET_ON_EQUIPMENT<br/>output remembered"| E
  V -->|"too flat to tell: usual move"| N
  N -->|"CHECK_EQ, other device: Apply again"| E
  N -->|"KEEP, preview tune: MEASURE_ON_PHONE_EQ<br/>(needsPhoneEqRun)"| M1
  N -->|"KEEP_LATEST or KEEP_BEST: Done (keeps this EQ)"| KP["Keep: one kept EQ per test (by its id, named after it),<br/>phone EQ on unless equipment"]
  R -.->|"Back"| E
  KP --> D(["Tune screen shows the tuned reading, no Continue (kept after a restart)<br/>key: Use this EQ whenever the car connects<br/>(offerAutoSwitch), else no key"])
  R -.->|"Measure again, nothing changed"| M1
  R -.->|"Discard this run: another run left stays on Result,<br/>none left"| E
  R -.->|"Ask AI to review, Measure it"| E
```

Every measurement starts the moment its key is pressed. Stock and Verify are measuring phases with no page: a closed, stopped or failed measurement returns to the step it started from. Tune is three screens (Set up, EQ, Result) plus the measuring screen. While Stock or Verify measures, the measuring screen shows the step bar with that step lit. Back follows `previousStep` (one step back); Exit leaves and remembers the step for Continue, never asking (2.36): the test is kept as it is. Discarding a test is on its ⋮ on Tests and in the results page's Manage test, and takes the EQ Keep made for it.

## Back (2.36, the rule in CLAUDE.md)

| Where | Back does |
|---|---|
| A dialog, menu, sheet or the full-screen graph | closes it |
| Measuring screen, sweep playing, spot 1 | stops; back where its key was |
| Measuring screen, a spot already measured (during a sweep or the countdown) | asks "Stop measuring?": Keep measuring, or Stop and drop |
| Measuring screen, saved or failed | closes it |
| AI review, Results page, Export, the TV or PC page | closes it (the page goes back to where it was opened) |
| Set up | the previous question; on the first (or on the sound screen opened "as last time") the Tune screen |
| Connect page | the Set up screen it came from, with its answers |
| Refine | the Tune screen (the test is kept; Continue returns; the measured or kept EQ is in use again) |
| Refine, "Set it on the head unit" opened from the ways | the list of ways |
| Result | Refine |
| Tune screen, EQ, Live, Settings | Tests |
| Tests | leaves the app |

## After every reading

| Screen | The one key | Other choices |
|---|---|---|
| Set up, one question per screen | What are you tuning: nothing pinned (a picture key picks and moves on); Is AutoTune on it: nothing pinned, two equal keys (Yes, AutoTune is on the TV/PC; No, use this phone only; in Simple Yes connects; skipped once remembered); Name it (Advanced only): Next; Play the test sound: Measure the stock system (Allow the mic and measure without access) | "car · as last time" and Change when it opened there; route, output, Test sound; Advanced: target, measurement options, tools |
| Measuring | See the result (closes itself when all checks pass), or Try again; between spots: Measure spot n now (starts by itself after 5 s) | Pause, Close and drop the spots, Check the level, Ask AI why, Close (nothing is saved); Back asks before dropping a measured spot |
| Refine, after stock | The recommended way, its fact as its second line: Use the phone's EQ and measure (Preview first when the phone's EQ damaged the treble before); Measure the stock again when the stock looks wrong; It's set, measure on equipment | The other ways, one fact each; Advanced: target, sliders, bands, files, AI |
| Result | Apply the new suggested EQ, Done (keeps this EQ / keeps the EQ of run n), Check the EQ reaches the speakers, Measure again, Set it on my equipment, or Switch on the phone's EQ and measure | The other moves, Measure again, Ask AI, All results, Discard this run |
| Tune screen | With an unfinished test: Continue is the dial key, New test under it; after Keep: the Tuned card, Use this EQ whenever <device> connects (phone EQ, Bluetooth route), else nothing pinned | Tune (new test); no Continue for a finished test |
| Home theatre page | Connect (by name, or an address, with :port when the TV or PC shows one; Simple offers it after 6 s; three status lines tick: AutoTune open there, found on this Wi-Fi, code entered); then nothing is pinned between tests; before the first EQ test only the device, Speakers, the room and the three tests: Set the levels, Test the distances and Test the EQ each sit in their own card, numbered 1 Levels, 2 Distances, 3 EQ; Next speaker / Measure seat n / Stop while a test runs (Stop also stops the TV or PC; a dropped link ends the test with "connection lost") | The big EQ on/off key (sends the last EQ or switches it off), Flavour (both modes, never measured), Check the EQ reaches the speakers, Disconnect; the target sound on the EQ card (both modes, kept per home theatre); after an EQ test a Refine card (the bands to set by hand, Share the EQ files; Advanced: bass and treble); the home theatre line opens Home theatres or PC speakers (the connected device's only, else grouped by device; pick, New, Rename, Delete; deleting the one whose EQ was last sent forgets that EQ); Advanced: EQ test seats. A TV or PC from 2.14: speaker by speaker |
| Test results page | A finished test: Open the EQ; an unfinished one: Continue tuning, with the move it leads to on its second line ("next: …") | Tune further (finished) or Open the EQ (unfinished), AI review (at the bottom, above Details) |

## Navigation map

```mermaid
flowchart LR
  subgraph Bar["Tab bar"]
    T["Tests"]
    EQ["EQ"]
    TU(("Tune"))
    L["Live"]
    ST["Settings"]
  end
  T -->|"tap a test"| RP["Results page<br/>over the current tab"]
  T -->|"⋮ Continue tuning (finished: Tune further)"| TU
  T -->|"New test"| TU
  RP -->|"unfinished: Continue tuning<br/>finished: Tune further"| TU
  RP -->|"finished: Open the EQ (main key)"| EQ
  RP -->|"AI review"| AI[["AI review sheet"]]
  EQ -->|"Verify this EQ: measures at once; the EQ in use stays"| TU
  EQ -->|"Advanced: Check the EQ reaches the speakers (measures at once)"| MV[["Measuring screen"]]
  EQ -->|"Advanced: Export EQ files"| X["Export page<br/>over the current tab"]
  ST -->|"Export EQ files"| X
  TU --> MV
  TU -->|"Ask AI"| AI
  AI -->|"Measure it"| TU
  L -->|"Advanced: Open EQ"| EQ
  TU -->|"Set up: Home theatre or PC speakers,<br/>AutoTune installed: Connect (looks for the device asked for;<br/>its home theatre opens; New makes another)"| HT["Home theatre page<br/>over the current tab"]
  HT -->|"Set the levels: pink noise per speaker,<br/>live meter, next after 3 s level"| TV(("AutoTune on the TV"))
  HT -->|"Test the distances: one sweep per speaker"| TV
  HT -->|"Test the EQ: every speaker together, 1-5 seats,<br/>then Use the EQ (one for every speaker)"| TV
  T -->|"a home theatre; Connect to AutoTune on a TV or PC,<br/>or one row per paired TV or PC, each opening that one"| HT
  TV -.->|"TV or PC from 2.14: speaker by speaker"| HT
  HT -->|"Test every speaker: the PC plays left and right;<br/>Use the EQ on the PC: Equalizer APO"| PC(("AutoTune on Windows"))
  ST -->|"Advanced: Use this device as the TV"| TVS["TV screen on this phone or tablet<br/>(TvActivity; Back returns;<br/>Pretend: off, 2.1, 3.1, 5.1, 7.1)"]
  HT -.->|"from another phone"| TVS
  W["Widgets, notification actions,<br/>Quick Settings tile"] -->|"EqActionReceiver"| BG(("background:<br/>app stays closed"))
  CW["TV or PC widget: EQ, Flavour"] -->|"CompanionActions: connect to the one it names, send"| TV
  CW -->|"its name"| HT
  SH["Shortcuts, routines,<br/>autotune://profile/name"] -->|"ApplyProfileActivity"| BG
  BT["Bluetooth device connects"] -->|"rules.txt"| BG
  FS(["First start"]) -->|"once (tutorialSeen)"| TUT["Tutorial over every screen<br/>7 cards: Skip, Next, Get started"]
  TUT -->|"Skip, Get started, Back on the first card"| TU
  TU -->|"Tuned card: See the results"| RP
  ST -->|"About: Replay the tutorial"| TUT
```

Back closes the newest page first, then returns a tab to Tests; on Tests it leaves the app. Inside Tune, Back walks the steps instead (see "Back" above).

Open improvements found while drawing these maps are in `BACKLOG.md` ("Flow review, 9 Nov 2026").
