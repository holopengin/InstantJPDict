# <img src="./logo.svg"> InstantJPDict

InstantJPDict is an Android application which provides instant Japanese-to-English dictionary lookups using a single-tap, on-device OCR (Optical Character Recognition) pipeline. Ideal for reading games, social media, or any other Japanese content where copying text is difficult.

It imports dictionaries in the Yomitan format such as [Jitendex, ](https://jitendex.org/pages/downloads.html)[JMDict, and KANJIDIC](https://github.com/yomidevs/jmdict-yomitan). Currently untested with other dictionaries.

## Install

<a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.holopengin.instantjpdict%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fholopengin%2FInstantJPDict%22%2C%22author%22%3A%22holopengin%22%2C%22name%22%3A%22InstantJPDict%22%2C%22additionalSettings%22%3A%22%7B%5C%22includePrereleases%5C%22%3Atrue%2C%5C%22fallbackToOlderReleases%5C%22%3Atrue%2C%5C%22autoApkFilterByArch%5C%22%3Atrue%7D%22%7D"><img src="docs/assets/obtainium-badge.png" alt="Get it on Obtainium" height="48"></a>

InstantJPDict is distributed through GitHub releases and is best installed with
[Obtainium](https://github.com/ImranR98/Obtainium). The badge adds this repo with
prereleases enabled, because the current releases are release candidates. If
you add `https://github.com/holopengin/InstantJPDict` by hand, enable **Include
prereleases**. The app requires Android 11+ on an arm64-v8a device.

See [docs/obtainium.md](docs/obtainium.md) for the release, versioning and
signing rules, and the [Releases page](https://github.com/holopengin/InstantJPDict/releases)
for direct APK downloads.

## Demo
<div><video controls src="https://github.com/user-attachments/assets/44073eb7-8ecc-45e8-8f89-f661ef5bba38"></video></div>










## Features
- **On-device OCR**: High-speed Japanese text recognition without an internet connection.
- **Screen OCR anywhere**: trigger it from the accessibility button or the accessibility shortcut — no floating button of ours.
- **Camera Mode**: Instant OCR for your physical books, manga, games, etc.
- **OCR Any Image**: Use Android's Share flow to get the same OCR view for any image.
- **Instant Lookup**: Tap recognized characters to see dictionary entries immediately.
- **Frictionless Corrections**: In the rare case the OCR makes a mistake, corrections are only a tap away. Alternatives for every character come from the same AI model's confidence scores, plus additional entries from an n-gram model and kanji decomposition tables.
- **Manual Lookups**: Lookup JP->EN (including Romaji input) and EN->JP within the main app.
- **Yomitan Dictionaries**: Imports Yomitan format dictionaries, with one-click installs for a curated selection.
- **Deinflection**: Support for verb and adjective conjugations, just like yomitan. Tap the first character of a word, and the dictionary form will surface.

## Roadmap
- [ ] Better, more consistent theming across the entire app
- [ ] Better scene-text detection for camera mode (keystone, curves, skew)

## Credits
The shipped OCR models are the **PP-OCRv6 small** detection and recognition pair from
**PaddleOCR**:
- [PP-OCRv6_small_det_onnx (Hugging Face)](https://huggingface.co/PaddlePaddle/PP-OCRv6_small_det_onnx)
- [PP-OCRv6_small_rec_safetensors (Hugging Face)](https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_safetensors)

This project was also heavily inspired by the **Yomitan** hover dictionary, uses its rule files,
and ingests its dictionary format:
- [Yomitan Repository](https://github.com/yomidevs/yomitan)

The shared overlay and app UI run on the **Rune** UI runtime
([anomalyco/rune](https://github.com/anomalyco/rune), MIT); its licence and
third-party notices, along with the bundled fonts, models, dictionary data
and Rust dependency licences, ship in the app under **MainActivity →
Licenses** (source texts in `app/src/main/assets/licenses/`; see
[docs/licenses.md](docs/licenses.md)).


## License
This project is licensed under the AGPL-v3 License. See the [LICENSE](LICENSE) file for details.
If you would like to use this code under a different license, please contact me. As this is a
learning tool I developed solely for myself and my friends, I would like to keep the project as free
and open as possible for individuals to use and hack on.
