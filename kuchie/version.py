"""Plan a stable Kuchie build. Only validated numeric versions reach Actions."""
import json
import os
import re
import subprocess
from pathlib import Path

UPSTREAM = "kuchie-app/Kuchie"
VERSION = r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)"


def plan(upstream, local, event, run):
    tag = upstream["tag_name"]
    if upstream["draft"] or upstream["prerelease"] or not re.fullmatch("v" + VERSION, tag):
        raise ValueError(f"Unexpected upstream release: {tag!r}")
    version = tag[1:]
    previous = local["tag_name"]
    current = re.fullmatch(r"v(" + VERSION + r")\+([0-9]+)", previous)
    if current:
        before = tuple(map(int, current[1].split(".")))
        after = tuple(map(int, version.split(".")))
        if after < before:
            raise ValueError("Upstream is older than our published app")
        if after == before and (event == "schedule" or 1000 + run <= int(current[2])):
            return {"build": "false"}
    elif previous != "kuchie-2.6.0-b3-1":
        raise ValueError(f"Unrecognized local release: {previous!r}")
    number = 1000 + run
    return dict(build="true", version=version, number=str(number), tag=f"{tag}+{number}")


def api(path):
    return json.loads(subprocess.check_output(["gh", "api", "repos/" + path]))


def main():
    repo = os.environ["GITHUB_REPOSITORY"]
    latest = api(UPSTREAM + "/releases/latest")
    local = api(repo + "/releases/latest")
    result = plan(latest, local, os.environ["GITHUB_EVENT_NAME"], int(os.environ["GITHUB_RUN_NUMBER"]))
    if result["build"] == "true":
        sha = api(UPSTREAM + "/commits/" + latest["tag_name"])["sha"]
        if not re.fullmatch("[0-9a-f]{40}", sha):
            raise ValueError("Invalid upstream SHA")
        result["sha"] = sha
    print(latest["tag_name"], local["tag_name"], result)
    with Path(os.environ["GITHUB_OUTPUT"]).open("a") as out:
        for key, value in result.items():
            print(f"{key}={value}", file=out)


if __name__ == "__main__":
    main()
