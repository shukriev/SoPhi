# Install and build

[← Back to the README](../README.md)


**Installers (no Java needed).** Download from the newest `cli-v*`
[release](https://github.com/shukriev/SoPhi/releases): `sophi-macos-arm64.pkg` (Apple Silicon), `sophi-macos-x64.pkg`
(Intel) or `sophi-windows-x64.msi`, open it, then run `sophi` in a new terminal. On Debian or
Ubuntu, `sudo apt install ./sophi-linux-x64.deb` (or `sophi-linux-arm64.deb`) puts it in `/opt/sophi`
with `sophi` in `/usr/local/bin`; `sudo apt remove sophi` takes both away. Until code signing is set up,
they are unsigned: on macOS approve the package once under System Settings → Privacy & Security;
on Windows choose "More info → Run anyway". To uninstall on macOS, delete `/Applications/sophi.app`
and `/usr/local/bin/sophi`; on Windows use Apps & features.

**One-liner (needs Java 21+).** No checkout required.

```bash
# macOS / Linux
curl -fsSL https://raw.githubusercontent.com/shukriev/SoPhi/main/scripts/get-sophi.sh | sh
```

```powershell
# Windows (PowerShell)
irm https://raw.githubusercontent.com/shukriev/SoPhi/main/scripts/get-sophi.ps1 | iex
```

Re-run to upgrade, or run `sophi update` (`/update` inside a session): it installs the newest release for a one-liner install
and downloads the right installer otherwise. `sophi` also says under its banner when a newer release is
out; it asks GitHub at most once a day and sends nothing about you (`update-check` in `/settings`
or `--no-update-check` turns it off). Set `SOPHI_VERSION=cli-v<x.y.z>` to pin a release
(`v<x.y.z>` up to 1.4.0). Maintainers release the CLI by pushing
a `cli-v*` tag (`.github/workflows/cli-release.yml`), and the SDK on its own by pushing a
`v*` tag (`release.yml`, Maven Central only); dry-run the Maven Central part first by running
`release.yml` by hand from main.

## 🚀 Build


```bash
mvn -q -DskipTests package
```

SoPhi runs on a local model by default: start Ollama, LM Studio or llama.cpp and it finds
the server itself. Claude is opt-in (`--provider claude --model <name>` with
`ANTHROPIC_API_KEY` set); SoPhi never picks a cloud model for you.

