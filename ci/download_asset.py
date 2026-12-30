#!/usr/bin/env python3
"""Download a private GitHub Release asset without forwarding auth across redirects."""
import sys
import urllib.request
import urllib.error
from pathlib import Path

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None

def main():
    if len(sys.argv) != 3:
        raise SystemExit("Usage: download_asset.py <asset_id> <output.zip>")
    asset_id, output = sys.argv[1], Path(sys.argv[2])
    token = __import__("os").environ.get("GH_TOKEN", "")
    if not token:
        raise SystemExit("GH_TOKEN is missing")
    api_url = f"https://api.github.com/repos/{__import__('os').environ['GITHUB_REPOSITORY']}/releases/assets/{asset_id}"
    req = urllib.request.Request(api_url, headers={
        "Accept": "application/octet-stream",
        "Authorization": f"Bearer {token}",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "ZIP2APK-GitHub-Action",
    })
    opener = urllib.request.build_opener(NoRedirect())
    try:
        response = opener.open(req, timeout=60)
    except urllib.error.HTTPError as error:
        if error.code not in (301, 302, 303, 307, 308):
            raise
        location = error.headers.get("Location")
        if not location:
            raise RuntimeError("GitHub asset API did not return a signed download URL")
        # The signed URL is fetched without the GitHub Authorization header.
        response = urllib.request.urlopen(location, timeout=120)
    output.parent.mkdir(parents=True, exist_ok=True)
    with response, output.open("wb") as target:
        while True:
            chunk = response.read(1024 * 1024)
            if not chunk:
                break
            target.write(chunk)
    if not output.exists() or output.stat().st_size == 0:
        raise RuntimeError("Downloaded release asset is empty")
    print(f"Downloaded asset {asset_id}: {output.stat().st_size} bytes")

if __name__ == "__main__":
    main()
