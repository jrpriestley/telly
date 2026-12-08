"""Writing channels.toml back out, after a change on the admin page.

Python reads TOML but doesn't write it, so this writes the few shapes channels.toml
has: strings, whole numbers, true/false, lists of those, inline tables (sources,
merge), and arrays of tables (channel, channel.block, package). Comments in the file
don't survive a save from the page; the header says so.
"""

import json

HEADER = """\
# telly's channels. Written by telly's admin page (https://homehub:8094), which keeps
# it valid; editing by hand works too, then `sudo telly check` and `sudo telly sync`.
# Comments here aren't kept when the page saves. docs/spec.md has every key.
"""


def value(v: object) -> str:
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, int):
        return str(v)
    if isinstance(v, str):
        return json.dumps(v, ensure_ascii=False)  # TOML's basic strings escape as JSON does
    if isinstance(v, list | tuple):
        return "[" + ", ".join(value(x) for x in v) + "]"
    if isinstance(v, dict):
        return "{ " + ", ".join(f"{key(k)} = {value(x)}" for k, x in v.items()) + " }"
    raise TypeError(f"can't write {type(v).__name__} to TOML")


def key(k: str) -> str:
    return k if k.replace("_", "").replace("-", "").isalnum() else json.dumps(k)


def _table(lines: list[str], header: str, table: dict, nested: tuple[str, ...] = ()) -> None:
    lines.append(header)
    for k, v in table.items():
        if k not in nested:
            lines.append(f"{key(k)} = {value(v)}")


def dump(data: dict) -> str:
    """channels.toml's text for ``data`` ({"rooms", "channel", "package", "view", "live"})."""
    lines = [HEADER]
    if data.get("rooms"):
        _table(lines, "[rooms]", data["rooms"])
        lines.append("")
    for channel in data.get("channel", []):
        _table(lines, "[[channel]]", channel, nested=("block",))
        for block in channel.get("block", []):
            _table(lines, "  [[channel.block]]", block)
        lines.append("")
    for package in data.get("package", []):
        _table(lines, "[[package]]", package)
        lines.append("")
    for view in data.get("view", []):
        _table(lines, "[[view]]", view)
        lines.append("")
    for channel in data.get("live", []):
        _table(lines, "[[live]]", channel)
        lines.append("")
    return "\n".join(lines).rstrip() + "\n"
