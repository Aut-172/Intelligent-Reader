"""Offline, declaration-only check that a proposed sync deployment stays disabled."""

import argparse
import json
import re
import stat
import sys
from pathlib import Path


MAX_BYTES = 65536
MAX_INSTANCES = 50
NAME_PATTERN = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}\Z")


class PreflightError(ValueError):
    pass


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise PreflightError("duplicate JSON key")
        result[key] = value
    return result


def require_fields(value, required, allowed, location):
    if not isinstance(value, dict):
        raise PreflightError(f"{location} must be an object")
    if set(value) - allowed:
        raise PreflightError(f"{location} contains unsupported fields (do not include credentials)")
    if required - set(value):
        raise PreflightError(f"{location} is missing required fields")


def validate(manifest):
    require_fields(manifest, {"schema_version", "instances"},
                   {"schema_version", "instances"}, "manifest")
    if type(manifest["schema_version"]) is not int or manifest["schema_version"] != 1:
        raise PreflightError("unsupported schema_version")
    instances = manifest["instances"]
    if not isinstance(instances, list) or not 1 <= len(instances) <= MAX_INSTANCES:
        raise PreflightError("instances must contain 1 to 50 entries")

    names = set()
    for index, instance in enumerate(instances):
        location = f"instances[{index}]"
        require_fields(instance, {"name", "env", "property_overrides"},
                       {"name", "env", "property_overrides"}, location)
        name = instance["name"]
        if not isinstance(name, str) or not NAME_PATTERN.fullmatch(name) or name in names:
            raise PreflightError(f"{location}.name must be unique and match [A-Za-z0-9_-] (1-64 characters)")
        names.add(name)
        require_fields(instance["env"], {"READER_SYNC_ENABLED"},
                       {"READER_SYNC_ENABLED"}, f"{location}.env")
        if instance["env"]["READER_SYNC_ENABLED"] != "false":
            raise PreflightError(f"{location}.env.READER_SYNC_ENABLED must be the string 'false'")
        overrides = instance["property_overrides"]
        require_fields(overrides, set(), {"reader.sync.enabled"},
                       f"{location}.property_overrides")
        if "reader.sync.enabled" in overrides and overrides["reader.sync.enabled"] != "false":
            raise PreflightError(f"{location}.property_overrides.reader.sync.enabled must be the string 'false'")
    return len(instances)


def check_file(path):
    if path.is_symlink():
        raise PreflightError("input must be a regular, non-symlink file")
    file_stat = path.stat()
    if not stat.S_ISREG(file_stat.st_mode):
        raise PreflightError("input must be a regular, non-symlink file")
    if file_stat.st_size > MAX_BYTES:
        raise PreflightError("input exceeds 65536 bytes")
    with path.open("rb") as input_file:
        data = input_file.read(MAX_BYTES + 1)
    if len(data) > MAX_BYTES:
        raise PreflightError("input exceeds 65536 bytes")
    try:
        manifest = json.loads(data.decode("utf-8"), object_pairs_hook=unique_object)
    except (UnicodeError, json.JSONDecodeError) as error:
        raise PreflightError("input must be valid UTF-8 JSON") from error
    return validate(manifest)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path, help="sanitized, sync-only JSON declaration")
    args = parser.parse_args(argv)
    try:
        count = check_file(args.manifest)
    except (OSError, PreflightError) as error:
        message = str(error) if isinstance(error, PreflightError) else "input file unavailable"
        print(f"FAIL: {message}", file=sys.stderr)
        return 1
    print(f"PASS: {count} declared instance(s) explicitly sync-disabled; offline only, not deployment approval")
    return 0


if __name__ == "__main__":
    sys.exit(main())
