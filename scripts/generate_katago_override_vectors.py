#!/usr/bin/env python3
"""Generate the -override-config vectors that KataGoCommandSpecVectorTest checks KG-next against.

KG-next reads each -override-config group as KataGo's ConfigParser::parseCommaSeparated does
(KataGoCommandSpec). The expected results come from KataGo itself: for every KataGo source the
bundled engines are built from (katagoSourceCommit in src/main/resources/katago-assets.json), this
script takes cpp/core/global.h, cpp/core/global.cpp and parseCommaSeparated with its helper
readDoubleQuotedValue (KataGo 1.19 and later) from cpp/core/config_parser.cpp with `git show`,
compiles them unchanged into a small harness, and records for each input below the keys and values
that KataGo version reads, or the error it stops on. The KataGo checkout is not touched.

Regenerate after changing the inputs below or an engine pin, on Linux or WSL with git and a C++17
compiler, from the repository root:

    python3 scripts/generate_katago_override_vectors.py --katago-repo ../KataGo-master

--check compares with the committed vectors instead of writing them.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "src/main/resources/katago-assets.json"
OUTPUT = ROOT / "src/test/resources/featurecat/lizzie/util/katago/tuning/katago-override-config-vectors.json"

CONFIG_PARSER = "cpp/core/config_parser.cpp"
GLOBAL_H = "cpp/core/global.h"
GLOBAL_CPP = "cpp/core/global.cpp"
PARSER = "map<string,string> ConfigParser::parseCommaSeparated("
HELPERS = ("static bool readDoubleQuotedValue(",)

HARNESS = r"""#include "core/global.h"

#include <iostream>

using namespace std;

struct ConfigParser {
  static map<string,string> parseCommaSeparated(const string& commaSeparatedValues);
};

// Copied unchanged from @CONFIG_PARSER@ at @COMMIT@.
@FUNCTIONS@
static string toHex(const string& s) {
  static const char* digits = "0123456789abcdef";
  string out;
  for(unsigned char c: s) {
    out += digits[c >> 4];
    out += digits[c & 15];
  }
  return out;
}

static string fromHex(const string& s) {
  string out;
  for(size_t i = 0; i+1 < s.size(); i += 2)
    out += (char)stoi(s.substr(i,2), nullptr, 16);
  return out;
}

// Reads one hex-encoded group per line and writes "ok key:value ..." or "refused message", in hex.
int main() {
  string line;
  while(getline(cin, line)) {
    string input = fromHex(line);
    try {
      map<string,string> keyValues = ConfigParser::parseCommaSeparated(input);
      cout << "ok";
      for(const auto& kv: keyValues)
        cout << ' ' << toHex(kv.first) << ':' << toHex(kv.second);
      cout << '\n';
    }
    catch(const ConfigParsingError& e) {
      cout << "refused " << toHex(e.what()) << '\n';
    }
  }
  return 0;
}
"""


def inputs() -> list[tuple[str, str]]:
    """The groups to read, as (name, group). A command-line argument cannot hold U+0000."""
    cases = [
        # Entries and the commas between them.
        ("empty group", ""),
        ("plain entries", "numSearchThreads=8,nnMaxBatchSize=16,cudaUseInt8=true"),
        ("empty and blank entries are skipped", ",a=1,, ,\t,b=2,"),
        ("only commas", ",,,"),
        ("equals signs inside a value", "a=b=c,d==e"),
        ("whitespace inside a value is kept", "logDir=C:\\kg logs\\  run"),
        ("line break inside an unquoted value", "a=1\nb=2,c=3"),
        # Whitespace around keys and values.
        ("ASCII whitespace around keys and values", " \tk \t= \t v \t,x\r\n=\r\ny\r\n"),
        ("vertical tab and form feed are trimmed", "k=\x0bv\x0c,\x0bx\x0c=1"),
        ("ideographic space is kept", "k=\u3000v\u3000,\u3000x=1"),
        ("no-break space is kept", "k=\u00a0v\u00a0,x\u00a0=1"),
        ("other Unicode spaces are kept", "a=\u2003v\u2003,b=\ufeffv,c=\u2028v,d=\u0085v\u0085"),
        ("ideographic space before a quote leaves the value unquoted", 'k=\u3000"x",n= \u3000"y"'),
        ("no-break space before a quote leaves its comma a separator", 'k=\u00a0"a,b=c"'),
        ("ideographic space alone is an entry without '='", "a=1,\u3000,b=2"),
        # Quoted values.
        ("quoted value keeps its commas", 'logDir="C:\\kg logs\\a,useFP16=false",numSearchThreads=4'),
        ("whitespace around quoted values", 'a = "x y" ,b=\t"z"\t,c="w"'),
        ("quoted value keeps its whitespace", 'a=" padded ",b="\t"'),
        ("empty quoted value", 'a="",b=1'),
        ("escaped quote and backslash", r'name="say \"hi\", \\ok",n=1'),
        ("other backslashes are kept", r'dir="C:\dir\a\nb\"q"'),
        ("value ending in an escaped backslash", r'a="C:\dir\\",b=1'),
        ("escaped backslash before an escaped quote", r'a="\\\"",b=1'),
        ("quote inside an unquoted value", 'a=x"y,b=1'),
        ("quote inside an unquoted value runs to the comma", 'a=x"y,z"=1'),
        # A group typed with \" whose backslashes reach KataGo, as off Windows.
        ("backslash before a quote leaves the value unquoted", r'logDir=\"run,useFP16=false,tag=trial\"'),
        ("backslashed quotes around entries, the last without '='", r'logDir=\"run,useFP16=false,trial\"'),
        ("quotes in keys", '"k"=v,k"=w'),
        ("quoted value with an equals sign", 'a="b=c",d=e'),
        ("non-ASCII paths", 'homeDataDir="C:\\Users\\홍길동\\KG data",logDir=D:\\기보\\로그'),
        # Shapes KG-next writes for a value it supplies (KataGoCommandSpec.writtenValue).
        ("written value with a comma and backslashes", r'logDir="C:\\kg,logs\\"'),
        ("written value that starts with a quote", r'name="\"quoted\" start"'),
        ("unquoted value with a quote and backslashes", r'plain=C:\dir\a"b.txt'),
        # Empty values, with which KataGo deletes a key.
        ("empty values", "a=,b= ,c=\t"),
        ("empty value at the end", "a=1,b="),
        # Empty keys.
        ("empty key", "=v"),
        ("blank key", " \t=v,a=1"),
        ("empty key with a quoted value", '="x,y"'),
        # Entries without '='.
        ("entry without '='", "flag"),
        ("entry without '=' before others", "flag,c=1"),
        ("entry without '=' after others", "c=1,flag"),
        ("entry without '=' between spaces", "c=1, flag ,d=2"),
        # Text after the closing quote.
        ("text after the closing quote", 'a="x" y,c=1'),
        ("thread count beside text after a closing quote", 'logDir="review" logs,numSearchThreads=2'),
        ("letter right after the closing quote", 'a="x"y'),
        ("second quoted part", 'a="x""y"'),
        ("equals sign after the closing quote", 'a="x"=y'),
        ("ideographic space after the closing quote", 'a="x"\u3000,b=1'),
        ("no-break space after the closing quote", 'a="x"\u00a0'),
        ("ASCII whitespace after the closing quote", 'a="x" \t\r\n,b="y" '),
        # Quotes left open.
        ("quote left open", 'a="x,b=1'),
        ("lone quote", 'a="'),
        ("closing quote escaped", r'a="x\"'),
        ("closing quote escaped before a comma", r'a="x\",b=1'),
        # The same key more than once.
        ("later value wins", "k=1,k=2"),
        ("later empty value wins", "k=1,k="),
        ("later value after an empty one", "k=,k=1"),
        ("later unquoted value after a quoted one", 'k="a,b",k=c'),
        ("same key after trimming", "k=1, k =2,\tk\t=3"),
        ("keys that differ by a Unicode space", "k=1,k\u3000=2,\u00a0k=3"),
        ("refused value after a valid one for the key", 'k=1,k="x" y'),
        ("valid value after a refused one for the key", 'k="x" y,k=1'),
        ("value after an entry without '=' for the key", "flag,flag=1"),
    ]
    for code in range(0x01, 0x21):
        c = chr(code)
        cases.append((f"U+{code:04X} around keys and values", f'a={c}v{c},b={c}"q"{c},{c}k{c}=w'))
        cases.append((f"U+{code:04X} after a closing quote", f'd="q"{c},e=1'))
    names = [name for name, _ in cases]
    if len(set(names)) != len(names):
        raise SystemExit("vector names must be unique")
    for name, group in cases:
        if "\0" in group:
            raise SystemExit(f"{name}: a command-line argument cannot hold U+0000")
    return cases


def git(repo: Path, *args: str) -> bytes:
    return subprocess.run(
        ["git", "-c", f"safe.directory={repo}", "-C", str(repo), *args],
        check=True,
        stdout=subprocess.PIPE,
    ).stdout


def extract_function(source: str, signature: str, required: bool = True) -> str:
    """The function that starts with a line beginning with signature, up to its closing '}' line."""
    lines = [line.rstrip("\r") for line in source.split("\n")]
    starts = [index for index, line in enumerate(lines) if line.startswith(signature)]
    if not starts and not required:
        return ""
    if len(starts) != 1:
        raise SystemExit(f"expected one definition starting with {signature!r}, found {len(starts)}")
    for end in range(starts[0] + 1, len(lines)):
        if lines[end] == "}":
            return "\n".join(lines[starts[0] : end + 1]) + "\n\n"
    raise SystemExit(f"no closing brace for {signature!r}")


def read_with_katago(repo: Path, commit: str, cxx: str, groups: list[str]) -> list[str]:
    """One harness output line per group, read by the KataGo source at commit."""
    config_parser = git(repo, "show", f"{commit}:{CONFIG_PARSER}").decode("utf-8")
    functions = "".join(extract_function(config_parser, helper, False) for helper in HELPERS)
    functions += extract_function(config_parser, PARSER)
    harness = (
        HARNESS.replace("@CONFIG_PARSER@", CONFIG_PARSER)
        .replace("@COMMIT@", commit)
        .replace("@FUNCTIONS@", functions)
    )
    with tempfile.TemporaryDirectory(prefix="katago-override-vectors-") as temp:
        work = Path(temp)
        (work / "core").mkdir()
        (work / "core/global.h").write_bytes(git(repo, "show", f"{commit}:{GLOBAL_H}"))
        (work / "core/global.cpp").write_bytes(git(repo, "show", f"{commit}:{GLOBAL_CPP}"))
        (work / "harness.cpp").write_text(harness, encoding="utf-8", newline="\n")
        subprocess.run(
            [cxx, "-std=c++17", "-O1", "-o", str(work / "harness"), "harness.cpp", "core/global.cpp"],
            check=True,
            cwd=work,
        )
        request = "".join(group.encode("utf-8").hex() + "\n" for group in groups)
        result = subprocess.run(
            [str(work / "harness")],
            input=request.encode("ascii"),
            check=True,
            stdout=subprocess.PIPE,
        )
    lines = result.stdout.decode("ascii").splitlines()
    if len(lines) != len(groups):
        raise SystemExit(f"harness answered {len(lines)} of {len(groups)} groups")
    return lines


def decode(line: str) -> dict[str, object]:
    status, _, rest = line.partition(" ")
    if status == "refused":
        return {"refused": bytes.fromhex(rest).decode("utf-8")}
    if status != "ok":
        raise SystemExit(f"unexpected harness output {line!r}")
    overrides: dict[str, str] = {}
    for pair in rest.split(" ") if rest else []:
        key, value = pair.split(":")
        overrides[bytes.fromhex(key).decode("utf-8")] = bytes.fromhex(value).decode("utf-8")
    return {"overrides": overrides}


def render(parsers: list[dict[str, object]], vectors: list[dict[str, object]]) -> str:
    """JSON with one vector per line; every non-ASCII or control character is escaped."""
    header = {
        "about": "What KataGo's -override-config parser (ConfigParser::parseCommaSeparated) of each "
        "bundled KataGo version reads from each input: the keys and values, or the error it stops "
        "on. Generated from KataGo's own code by scripts/generate_katago_override_vectors.py; change "
        "the inputs there and regenerate instead of editing this file.",
        "kataGoParsers": parsers,
    }
    lines = ["{"]
    lines += [f"  {json.dumps(key)}: {json.dumps(value)}," for key, value in header.items()]
    lines.append('  "vectors": [')
    lines.append(",\n".join("    " + json.dumps(vector) for vector in vectors))
    lines += ["  ]", "}"]
    return "\n".join(lines) + "\n"


def bundled_parsers() -> dict[str, str]:
    """The KataGo source commit of each KataGo version a bundled engine is built from, newest first."""
    assets = json.loads(ASSETS.read_text(encoding="utf-8"))
    pins = {assets["katagoVersion"]: {assets["katagoSourceCommit"]}}
    for asset in assets["assets"].values():
        if "katagoSourceCommit" in asset:
            version = asset.get("katagoVersion", assets["katagoVersion"])
            pins.setdefault(version, set()).add(asset["katagoSourceCommit"])
    for version, commits in pins.items():
        if len(commits) != 1:
            raise SystemExit(f"KataGo {version} is pinned to {len(commits)} commits; vectors key by version")
    versions = sorted(pins, key=lambda version: tuple(int(part) for part in version.split(".")), reverse=True)
    return {version: next(iter(pins[version])) for version in versions}


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--katago-repo", type=Path, required=True, help="a local KataGo clone")
    parser.add_argument("--cxx", default="g++", help="C++17 compiler (default: g++)")
    parser.add_argument("--output", type=Path, default=OUTPUT)
    parser.add_argument("--check", action="store_true", help="compare instead of writing")
    args = parser.parse_args(argv)

    repo = args.katago_repo.resolve()
    cases = inputs()
    groups = [group for _, group in cases]
    parsers: list[dict[str, object]] = []
    readings: dict[str, list[dict[str, object]]] = {}
    for version, pin in bundled_parsers().items():
        commit = git(repo, "rev-parse", "--verify", f"{pin}^{{commit}}").decode("ascii").strip()
        sources = {
            path: git(repo, "rev-parse", f"{commit}:{path}").decode("ascii").strip()
            for path in (CONFIG_PARSER, GLOBAL_H, GLOBAL_CPP)
        }
        parsers.append({"version": version, "commit": commit, "sources": sources})
        readings[version] = [decode(line) for line in read_with_katago(repo, commit, args.cxx, groups)]
    vectors = [
        {"name": name, "input": group, "kataGo": {version: read[index] for version, read in readings.items()}}
        for index, (name, group) in enumerate(cases)
    ]
    text = render(parsers, vectors)
    summary = ", ".join(
        f"KataGo {version} refuses {sum(1 for read in readings[version] if 'refused' in read)}"
        for version in readings
    )

    if args.check:
        current = args.output.read_text(encoding="utf-8") if args.output.exists() else None
        if current != text:
            print(f"{args.output} differs from what KataGo reads; regenerate it", file=sys.stderr)
            return 1
        print(f"{args.output} matches KataGo ({len(vectors)} vectors; {summary})")
        return 0
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(text, encoding="utf-8", newline="\n")
    print(f"wrote {args.output}: {len(vectors)} vectors ({summary})")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
