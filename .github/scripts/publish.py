"""Create and verify draft first; expose only a new, authenticated asset."""
import hashlib, json, os, pathlib, re, subprocess, time

def gh(*args):
    return subprocess.check_output(["gh", *args], text=True).strip()

version = os.environ["RELEASE_VERSION"]
sha, repo = os.environ["GITHUB_SHA"], os.environ["GITHUB_REPOSITORY"]
assert os.environ["GITHUB_REF"] == "refs/heads/main"
assert os.environ["GITHUB_EVENT_NAME"] == "workflow_dispatch"
assert re.fullmatch(r"(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)", version)
assert re.fullmatch(r"[0-9a-f]{40}", sha)
tag = f"v{version}"
name = f"ShiguangCinema-Android-TV-v{version}.apk"
out = pathlib.Path("ci-output")
assert sorted(p.name for p in out.iterdir()) == [name]
digest = hashlib.sha256((out/name).read_bytes()).hexdigest()
assert digest == os.environ["RELEASE_SHA256"]
def releases():
    return [r for page in json.loads(gh("api", "--paginate", "--slurp", f"repos/{repo}/releases?per_page=100")) for r in page]
for r in releases():
    if r["tag_name"] == tag:
        raise SystemExit(f"Release {tag} already exists; no changes made.")
    m = re.fullmatch(r"v(\d+)\.(\d+)\.(\d+)", r["tag_name"])
    if m and not r["draft"] and not r["prerelease"]:
        assert tuple(map(int,version.split("."))) > tuple(map(int,m.groups())), "Release version must increase"
refs = json.loads(gh("api",f"repos/{repo}/git/matching-refs/tags/{tag}"))
assert not any(r["ref"] == f"refs/tags/{tag}" for r in refs), "Tag already exists"
notes=os.environ.get("RELEASE_NOTES","").strip() or f"Android/TV {version}: GitHub Actions build and automated tests succeeded; real-device validation is separate."
subprocess.run(["gh","release","create",tag,str(out/name),"--repo",repo,"--target",sha,"--title",f"时光影院 v{version}","--notes",notes,"--draft"],check=True)
matches=[r for r in releases() if r["tag_name"]==tag]
assert len(matches)==1 and matches[0]["draft"] and matches[0]["target_commitish"]==sha
rid=int(matches[0]["id"])
for _ in range(12):
    assets=[a for page in json.loads(gh("api","--paginate","--slurp",f"repos/{repo}/releases/{rid}/assets?per_page=100")) for a in page]
    if len(assets)==1 and assets[0]["name"]==name and assets[0]["digest"]=="sha256:"+digest and assets[0]["state"]=="uploaded" and assets[0]["size"]==(out/name).stat().st_size:
        break
    time.sleep(5)
else:
    raise SystemExit("Asset verification failed; left draft unpublished.")
subprocess.run(["gh","api","-X","PATCH",f"repos/{repo}/releases/{rid}","-F","draft=false","-f","make_latest=true","--silent"],check=True)
result=json.loads(gh("api",f"repos/{repo}/releases/{rid}"))
assert not result["draft"] and not result["prerelease"] and result["tag_name"]==tag
assert {a["name"]:a["digest"] for a in result["assets"]}=={name:"sha256:"+digest}
print(result["html_url"])
