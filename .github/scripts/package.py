"""Verify Android package identity/version from the build, never publish CI-only packages."""
import hashlib, os, pathlib, re, shutil, subprocess
src = pathlib.Path("app/build.gradle.kts").read_text(encoding="utf-8")
version = re.search(r'versionName\s*=\s*"(\d+\.\d+\.\d+)"', src).group(1)
code = re.search(r'versionCode\s*=\s*(\d+)', src).group(1)
publish = os.environ["PUBLISH"].lower() == "true"
signed = publish or os.environ.get("SIGN_VERIFY", "").lower() == "true"
apk = (pathlib.Path(os.environ["RUNNER_TEMP"]) / "signed.apk" if signed else
       pathlib.Path("app/build/outputs/apk/release/app-release-unsigned.apk"))
assert apk.is_file() and apk.stat().st_size > 0
aapt = pathlib.Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0/aapt"
badging = subprocess.check_output([str(aapt), "dump", "badging", str(apk)], text=True)
package = re.search(r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", badging).groups()
assert package == ("com.lshai.cloudscreen", code, version), f"Unexpected package identity/version {package}"
out = pathlib.Path("ci-output")
out.mkdir()
name = f"ShiguangCinema-Android-TV-v{version}.apk" if publish else f"{'SIGNED' if signed else 'UNSIGNED'}-CI-ONLY-ShiguangCinema-Android-TV-v{version}.apk"
dest = out / name
shutil.copyfile(apk, dest)
digest = hashlib.sha256(dest.read_bytes()).hexdigest()
with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as f:
    f.write(f"version={version}\nsha256={digest}\n")
print(f"Verified package {package[0]} version {version} ({code}), {dest.stat().st_size} bytes, SHA-256={digest}")
