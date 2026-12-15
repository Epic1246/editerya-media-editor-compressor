# Security & Privacy Policy

Editerya performs all video compression, trimming, remuxing, subtitle rendering, speech recognition, and subtitle translation **100% locally on your device**. It collects no analytics, telemetry, or personal data, and never uploads user media to any server. Network access is used exclusively when the user explicitly opts in to download open-source offline AI model files into private app storage.

## Supported Versions

Security and reliability fixes are applied to the latest release on the `main` branch.

## Reporting a Vulnerability

If you discover a security or data-integrity issue (for example in SAF URI handling, custom FFmpeg command parsing, subtitle parsing, model download verification, or release packaging):

1. Please open a private security advisory via GitHub's **Security → Advisories → Report a vulnerability** page on this repository, or contact the maintainer before publicly disclosing details.
2. Include reproduction steps, Android version, device model (if hardware-codec related), and affected app version so the issue can be verified and patched quickly.

## Verifying Official Releases

Official `Editerya.apk` releases are compiled transparently in public GitHub Actions (`.github/workflows/build-apk.yml`) directly from this repository's source code and published with two independent integrity checks:

1. **Sigstore SLSA Build Provenance Attestation:** Release APKs are cryptographically attested via `actions/attest-build-provenance`, proving the exact APK binary was produced by this repository's GitHub Actions workflow from the tagged commit:
   ```bash
   gh attestation verify Editerya.apk -R Cres246/editerya-media-editor-compressor
   ```
2. **Permanent Android Signing Certificate:** Verify the APK's v2/v3 signing certificate fingerprint matches the official permanent `com.editerya` release key (`707260dfdff21ecd05b4c50f6f50e1c0f427f4736838560fe4c101d3e2db175f`):
   ```bash
   apksigner verify --print-certs Editerya.apk
   ```
