# Ask AI evaluation

These checks used a temporary vault with public-domain speech. No recordings, vectors, API keys or test vaults are included. All three recordings had generic titles to keep the semantic search from relying on filenames.

| Recording | Query topic | Top hit on the original timeline |
| --- | --- | --- |
| [Neil Armstrong, Apollo 11](https://commons.wikimedia.org/wiki/File%3AArmstrong_Small_Step.ogg) | A giant leap for mankind | Sample 1 · 00:12–00:24 |
| [Franklin Roosevelt, Pearl Harbor](https://commons.wikimedia.org/wiki/File%3A1941_Roosevelt_speech_pearlharbor_p1.ogg) | Attack on the United States in December 1941 | Sample 2 · 00:00–00:15 |
| [Gettysburg Address, read by Britton Rea](https://commons.wikimedia.org/wiki/File%3AGettysburg_by_Britton.ogg) | A nation founded on liberty and equality | Sample 3 · 00:00–00:14 |

The live Gemini Embedding 2 check ranked the expected recording first in all three cases. With the same index, Gemini 4 Neon called semantic search, received four excerpts and cited Sample 1 for the small-step question. A second check used metadata lookup and requested the first 36 seconds of Sample 3. Neon identified liberty and equality, returned a citation and the client issued a Files API deletion request. These tests cover the API integration and excerpt selection. They do not measure general accuracy on personal journals, languages, accents or background noise.

## Repeat the local check

Download the three original Ogg files above to a separate directory. Use the exact filenames below. Run this from the Android project root with FFmpeg and the Android build prerequisites installed.

```sh
export STOIC_PUBLIC_AUDIO=/absolute/path/to/public-speech
for name in Armstrong_Small_Step 1941_Roosevelt_speech_pearlharbor_p1 Gettysburg_by_Britton
do
  ffmpeg -i "$STOIC_PUBLIC_AUDIO/$name.ogg" -t 36 -ar 16000 -ac 1 -f s16le "$STOIC_PUBLIC_AUDIO/$name.ogg.pcm"
done
./gradlew -PscreenTest :app:testDebugUnitTest --tests '*PublicAudioTest' --rerun
```

By default this runs locally and checks the window sizes and exact PCM byte alignment after encryption, decryption and WAV extraction. It does not contact Gemini. With no fixture directory the test is skipped. The separate live checks require an explicit credential pipe and incur Google API usage. Never put a key in source code, command arguments, Gradle properties or test fixtures.
