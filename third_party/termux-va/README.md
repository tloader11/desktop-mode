# termux-va (bundled in the Desktop Modus APK)

The Desktop Modus app's APK contains two unmodified binaries of **termux-va 0.1.0** by
lfdevs: `termux-va` (the MediaCodec daemon behind Mesa's `termuxva` VA-API driver) and
`tva-probe` (its health check). They are not in this repository; the build takes them from
`downloads/termux-va/bin/` (see below) and leaves them out if they're missing.

- Project: https://github.com/lfdevs/termux-va
- License: GNU General Public License v3.0 ([LICENSE](LICENSE), also bundled in the APK as
  `termux-va-LICENSE.txt`)
- Version: 0.1.0, release file `termux-va_0.1.0_aarch64.deb`
  (sha256 `e278372d65b11337d6b73d8be2399763f7273637c7b12c975a5afac7939626fb`)
- Binaries, from `data/data/com.termux/files/usr/bin/` in that package:
  - `termux-va` sha256 `927f92a0ac77b7b96e5e9f28b19f6bc1665ea536cc6cc62d734e4a8e675bd944`
  - `tva-probe` sha256 `6bce8c6cbfeadf9eba7a6a4f21494f9be97c570c35c8c386072951922c28f28b`
- Corresponding source: tag `0.1.0` of the project,
  https://github.com/lfdevs/termux-va/archive/refs/tags/0.1.0.tar.gz
  (sha256 `6679a8621c31b7cbdeafeec00058a8e5800c5a77f55899efca36325151fa3a50`)

termux-va runs as a separate program (the app installs it to `/data/local/termux-va/` and
the Debian start script runs it); Desktop Modus does not link against it, so the app's own
code stays under Apache-2.0.

**Publishing an APK:** run `tools/release.sh`. It builds the APK and puts it in `dist/` together
with this source archive (checksum-checked) and a `SHA256SUMS` file; upload all of them to the
same GitHub release, so the corresponding source is offered next to the binaries (GPL-3.0
section 6).

## Getting the binaries for a build

1. Download `termux-va_0.1.0_aarch64.deb` from the project's 0.1.0 release into
   `downloads/termux-va/` and check its sha256.
2. Unpack it (an `ar` archive with `data.tar.xz`) and copy `termux-va` and `tva-probe` from
   `data/data/com.termux/files/usr/bin/` to `downloads/termux-va/bin/`.

The `bundleTermuxVa` Gradle task checks both checksums before bundling.
