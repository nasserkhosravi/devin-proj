"""Check Devin pull request routing and changed paths using local Git history."""

import argparse
import os
import re
import subprocess

MODULES = {
    "presenter": ("present-app",),
    "write": ("devin-write", "devin-write-no-op"),
    "write-okhttp": ("devin-write-okhttp", "devin-write-okhttp-no-op"),
    "lib-har": ("lib-har",),
    "skill": ("devin-skill",),
}
RELEASE = re.compile(r"(" + "|".join(MODULES) + r")-release-[0-9]+\.[0-9]+\.[0-9]+")
SETUP_TARGET = "presenter-release-4.12.0"
PRE_SETUP = "2f2e6dfeb202bd8901c74481722e082cecc999c1"
SETUP_FILES = {
    ".factory/README.md",
    ".github/ISSUE_TEMPLATE/bug.yml",
    ".github/ISSUE_TEMPLATE/feature.yml",
    ".github/pull_request_template.md",
    ".github/workflows/factory-policy.yml",
    "scripts/factory/check_policy.py",
}


def check(args):
    releasing = args.base == "main"
    target = args.head if releasing else args.base
    release = RELEASE.fullmatch(target)
    if not release:
        raise SystemExit("Expected a component release branch, got " + repr(target))
    if args.fork and (releasing or args.head == "main"):
        raise SystemExit("Release and main sync branches must belong to this repository.")
    if not releasing:
        if args.head == "main":
            print("Sync from main. Review the sync history before merging.")
            return
        if RELEASE.fullmatch(args.head) or not re.fullmatch("[a-z0-9]+(-[a-z0-9]+)*", args.head):
            raise SystemExit("Expected a kebab-case feature or fix branch.")

    modules = MODULES[release.group(1)]
    setup = target == SETUP_TARGET and args.head == "factory-setup" and not args.fork
    diff = subprocess.check_output([
        "git", "diff", "--name-only", "--no-renames", "-z", "--end-of-options",
        args.base_rev + "..." + args.head_rev, "--",
    ])
    invalid = []
    for path in os.fsdecode(diff).split("\0"):
        if not path:
            continue
        if setup:
            allowed = path in SETUP_FILES
        elif releasing and target == SETUP_TARGET and path in SETUP_FILES:
            allowed = True
        elif releasing and target == SETUP_TARGET and path.startswith("docs/superpowers/"):
            # Preserve only the exact documentation already in this release.
            allowed = subprocess.call([
                "git", "--literal-pathspecs", "diff", "--quiet", "--end-of-options",
                PRE_SETUP, args.head_rev, "--", path,
            ]) == 0
        else:
            module, _, relative = path.partition("/")
            allowed = module in modules and bool(relative)
            if not releasing:
                if relative == "CHANGELOG.md" or (module == "devin-skill" and relative == "VERSION"):
                    allowed = False
        if not allowed:
            invalid.append(path)
    if invalid:
        raise SystemExit("Outside allowed scope for " + target + ": " + repr(invalid))
    print("Branch route and paths passed for " + target)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("base", "head", "base_rev", "head_rev"):
        parser.add_argument(name)
    parser.add_argument("--fork", action="store_true")
    check(parser.parse_args())
