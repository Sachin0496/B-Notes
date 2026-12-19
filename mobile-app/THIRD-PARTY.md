# Third-party software and model notices

Keep this file and the [notices directory](notices/) with the Android build and offline model pack. Retain the original license and origin files in the model folders. These notices describe upstream materials only. Each upstream license applies to its own component.

## Android runtime

| Component | Source and notices |
| --- | --- |
| sherpa-onnx 2.0.4 | The bundled `app/libs/sherpa-onnx-2.0.4.aar` matches the [k2-fsa release](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.4) by SHA-256. [Apache 2.0](notices/Apache-2.0.txt) |
| ONNX Runtime 1.28.2 | The sherpa-onnx AAR includes Microsoft's [native runtime](https://github.com/microsoft/onnxruntime/tree/v1.28.2). [MIT license](notices/ONNX-Runtime-MIT.txt) and [third-party notices](notices/ONNX-Runtime-ThirdPartyNotices.txt) |
| Google LiteRT and LiteRT GPU 2.5.0 | Both [LiteRT](https://github.com/google-ai-edge/LiteRT) Android archives supply the same [license](notices/LiteRT/LICENSE) and [third-party notices](notices/LiteRT/THIRD_PARTY_NOTICE.txt). |
| Google LiteRT-LM 0.19.1 | [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) Android archive [license](notices/LiteRT-LM/LICENSE) and [third-party notices](notices/LiteRT-LM/THIRD_PARTY_NOTICE.txt) |

The [Android build](app/build.gradle.kts) also uses [AndroidX and Jetpack Compose](https://github.com/androidx/androidx), [Kotlin](https://github.com/JetBrains/kotlin), [Kotlin coroutines](https://github.com/Kotlin/kotlinx.coroutines) and [Gson](https://github.com/google/gson) under [Apache 2.0](notices/Apache-2.0.txt). The APK retains AndroidX license entries in `META-INF`.

## Offline models

The [model checksums](verified/model-checksums.sha256) identify the deployed files. Paths below are relative to `models-cache/`.

| Files and purpose | Origin and terms |
| --- | --- |
| `vad/silero_vad_v5.onnx` detects speech | [Silero Team](https://github.com/snakers4/silero-vad), distributed as the [sherpa-onnx V5 file](https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad_v5.onnx). [MIT license](notices/Silero-MIT.txt) |
| `asr/` transcribes speech | NVIDIA [Nemotron 3.5 ASR Streaming 0.6B](https://huggingface.co/nvidia/nemotron-3.5-asr-streaming-0.6b). The three INT8 ONNX graphs and token list match the [560 ms export](https://huggingface.co/csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11/tree/ab43d895f5985b1bbab8b6eac8607fcdc05343f3). [OpenMDW 1.1](notices/OpenMDW-1.1.txt) and [export notes](notices/Nemotron-ASR-README.md) |
| `diarization-nemotron/` identifies speaker turns | NVIDIA [Nemotron 3 Diarization](https://huggingface.co/nvidia/Nemotron-3-Diarization), [LiteRT Community conversion](https://huggingface.co/litert-community/Nemotron-3-Diarization-LiteRT/tree/0508a6a5a68ab9e87abeee8185760e3a10cb67d5). [OpenMDW 1.1](notices/OpenMDW-1.1.txt), [model origin and changes](notices/Nemotron-Diarization-NOTICE.txt) and [Android adapter changes](notices/Nemotron-Android-NOTICE.txt) |
| `diarization-seg/` segments speech on CPU | CNRS [pyannote segmentation 3.0](https://huggingface.co/pyannote/segmentation-3.0), distributed in the [sherpa-onnx segmentation archive](https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2). [MIT license](notices/pyannote-MIT.txt) |
| `diarization-emb/` computes speaker embeddings | [3D-Speaker ERes2Net, English VoxCeleb 16 kHz](https://www.modelscope.cn/models/iic/speech_eres2net_sv_en_voxceleb_16k/summary), distributed as the [sherpa-onnx ONNX file](https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx). [Apache 2.0](notices/Apache-2.0.txt) |
| `llm/qwen3-1.7b.litertlm` drafts notes | [Qwen3-1.7B](https://huggingface.co/Qwen/Qwen3-1.7B) by the Qwen team. The local filename refers to the [LiteRT Community quantized model](https://huggingface.co/litert-community/Qwen3-1.7B/blob/3e71fdc616e563401dead2e0992fbf39c79390f6/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm). [Apache 2.0](notices/Apache-2.0.txt) |

## Hinglish vocabulary

The [vocabulary notice](notices/Hinglish-NOTICE.txt) credits AI4Bharat's [IndicVoices](https://huggingface.co/datasets/ai4bharat/IndicVoices) and [mixed-script training annotations](https://huggingface.co/datasets/dianavdavidson/indicvoices-hinglish-spontaneous). It describes the spelling changes and links to the [CC BY 4.0 license](https://creativecommons.org/licenses/by/4.0/) for IndicVoices. The vocabulary contains no dataset recordings or complete utterances.
