"""Turn the synthetic three-voice fixture into a rapid handoff with a quieter second voice."""
import array
from pathlib import Path
import sys
import wave

with wave.open(str(Path(__file__).resolve().parents[1] / "samples" / "three-voices.wav")) as src:
    rate = src.getframerate()
    assert (src.getnchannels(), rate, src.getsampwidth()) == (1, 16000, 2)
    data = array.array("h", src.readframes(src.getnframes()))
    if sys.byteorder != "little":
        data.byteswap()
# Drop the long pauses. The Hindi voice is approximately 12 dB quieter than in the source.
mix = array.array("h")
for start, end, gain in ((0, 5.45, 1), (7.30, 11.19, .25), (13.07, 18.55, 1)):
    mix.extend(int(x * gain) for x in data[round(start * rate):round(end * rate)])
if sys.byteorder != "little":
    mix.byteswap()
with wave.open(sys.argv[1], "wb") as output:
    output.setparams((1, 2, rate, 0, "NONE", "not compressed"))
    output.writeframes(mix.tobytes())
