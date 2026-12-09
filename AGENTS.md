# AGENTS.md

Rules for any coding agent working in this repo. Architecture and commands: see `CLAUDE.md`.

- Build/test runs in GitHub Actions only. The Termux device has no JDK. Push, then read the run with `gh run watch` / `gh run view --log-failed`.
- Git needs `-c safe.directory=/storage/emulated/0/Download/Vcam` on this device.
- Never commit signing material: `keystore.properties`, `*.keystore`, `*.jks`, `*.p12`, passwords. The repo is public. Signing secrets live in GitHub Actions secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.
- Do not edit `app/src/main/java/androidxc/` (vendored forks) beyond what a feature needs.
- Changing `ImageSaver` crop code: keep the R8 rule in `app/proguard-rules.pro` in sync.
- Verify CameraX/Android API names against current docs before using them. CameraX is 1.7.0.
- One roadmap step per commit. Conventional commit style. Add a `CHANGELOG.md` entry in the same commit.
- Ultra HDR, HDR video and night mode can only be verified on the S25 Ultra; say so instead of claiming they work.
- Subagents: use them only when the user asks.
