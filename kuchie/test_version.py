from version import plan


def check(tag, local="v2.6.0+1004", event="schedule", run=5, **overrides):
    source = dict(tag_name=tag, draft=False, prerelease=False)
    return plan({**source, **overrides}, {"tag_name": local}, event, run)


assert check("v2.6.0", "kuchie-2.6.0-b3-1", "push", 4)["tag"] == "v2.6.0+1004"
assert check("v2.6.0") == {"build": "false"}
assert check("v2.6.0", event="push", run=4) == {"build": "false"}
assert check("v2.6.0", event="push")["tag"] == "v2.6.0+1005"
assert check("v2.6.0", event="workflow_dispatch")["build"] == "true"
assert check("v2.6.1")["tag"] == "v2.6.1+1005"
assert check("v2.10.0")["version"] == "2.10.0"
for tag, flags in [("v2.5.9", {}), ("ios-runtime-v19", {}), ("v3.0.0-beta", {}),
                   ("v3.0.0", {"draft": True}), ("v3.0.0", {"prerelease": True})]:
    try:
        check(tag, **flags)
    except ValueError:
        continue
    raise AssertionError(tag)
print("Release planning checks passed")
