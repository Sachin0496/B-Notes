# Offline Hinglish transcription check

19 December 2026 · Host replay · No APK build or device session

## Result

Across 48 held-out human recordings from 23 speakers, the change reduced word errors on 26 clips, left 21 tied and increased errors on one. The same audio and decoder results were used before and after. The remaining error rate is substantial.

| Held-out measure | Previous | Revised |
| --- | ---: | ---: |
| Overall word error rate, lower is better | 256/545 (47.0%) | 221/545 (40.6%) |
| Spontaneous conversation word error rate | 131/297 (44.1%) | 107/297 (36.0%) |
| Technical speech word error rate | 125/248 (50.4%) | 114/248 (46.0%) |
| English reference words matched in order | 27/122 (22.1%) | 64/122 (52.5%) |
| English output words matching the reference | 27/48 (56.3%) | 64/103 (62.1%) |
| Devanagari reference words matched in order | 321/420 (76.4%) | 319/420 (76.0%) |

Both lost Devanagari matches were English terms. The technical references used “टैब” and “क्लिक” where the revision wrote “tab” and “click”. The strict scores count these as errors. The spontaneous set retained 180 of 250 Devanagari reference words in both runs.

## What changed

Hinglish mode uses the existing automatic and optional English recognitions. It checks time alignment and pronunciation, then restores familiar English spellings even when both decoders produced Devanagari. The local vocabulary covers 618 words with 724 spelling variants. Short ambiguous forms require context. A conflicting English pass cannot override a span when the two passes disagree on the number of recognized negations. Unconfirmed English continuations stop at the last complete sentence before a negation.

Live previews, saved audio and final speaker-timed text use the same selection function. Explicit Hindi and English modes bypass it. The acoustic weights, microphone, Bluetooth transport, diarization model and notes code are unchanged.

## Checks

- All 125 targeted JVM checks passed, including 15 new script tests and one additional local notes compatibility check. This was a focused run using cached dependencies and isolated test output.
- 1,242 partial and final results from six replay sets passed the time-order, segment-boundary and text consistency checks. These include 72 human clips, 18 new synthetic cases, 29 earlier controls and nine additional runs through the glasses μ-law codec.
- In six synthesized laptop variations from four voices, both product terms appeared as “laptop” and “MacBook” every time. Three runs still had other recognition errors. Two heard “फास” for “पास” and one heard “dollar” for the article. A successful run produced “मेरे पास यह laptop है and it's a MacBook”. This was synthetic speech. No recording of the user's voice was available.
- Replaying three of those versions through the glasses codec also preserved both product terms. This checks encoding and decoding only.
- On the Mac JVM, the 95th percentile for transcript selection went from 27 to 36 microseconds over 40,080 calls per version, after warm-up. This excludes neural inference, capture and the UI. Device latency, battery use and end-to-end phone accuracy remain unmeasured.

## Method

The host used Sherpa-ONNX 2.0.4 and the local Nemotron INT8 weights, 16 kHz mono PCM, 100 ms packets, 320 ms initial padding and the app's 1.1 second endpoint rule. The Kotlin merge and script logic ran on the paired token and timestamp streams. Human samples came from the test splits of [MUCS-Hinglish](https://huggingface.co/datasets/dianavdavidson/MUCS-Hinglish) and [IndicVoices Hinglish spontaneous](https://huggingface.co/datasets/dianavdavidson/indicvoices-hinglish-spontaneous). Each source supplied 12 development and 24 evaluation clips. Development and evaluation speakers did not overlap. The vocabulary used separate training-set word alignments, reviewed for consistency, and hand-added common spellings.

The 48 evaluation clips totalled about 4.2 minutes. Each had both scripts in its reference. This sample measures short mixed-language utterances. It does not represent a long meeting, overlapping speakers or a particular phone microphone.

Word error rate uses the total substitutions, insertions and deletions across clips divided by the reference word count. Scoring ignores case, punctuation outside words and nukta differences. It keeps script changes and counts digits. Per-script matches use the longest common subsequence within each clip after separating Latin and Devanagari words. These scores measure spelling and recognition together.

### Held-out test row indices

- MUCS-Hinglish — 1003, 1006, 1033, 1046, 1066, 1076, 1562, 1583, 1593, 1600, 1635, 1642, 2162, 2163, 2165, 2212, 2221, 2228, 2803, 2804, 2873, 2882, 2888, 2895
- IndicVoices — 1053, 1066, 1087, 1088, 1092, 1097, 1574, 1589, 1593, 1597, 1622, 1629, 2157, 2162, 2163, 2165, 2243, 2245, 2800, 2806, 2822, 2855, 2859, 2861
