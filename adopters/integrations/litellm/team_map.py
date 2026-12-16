# Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Builds the team map Aegis reads with claimGroups[].mapFile, from LiteLLM's own team list.

LiteLLM's signed MCP token names the caller's team by id (the act.sub claim). Aegis turns that id
into a project group with a map. This script writes the map as a file, so a new project does not
mean editing the Aegis configuration by hand:

    {"<team id>": "project:<team alias>", ...}

Python standard library only. It reads; it changes nothing in LiteLLM.

    LITELLM_MASTER_KEY=sk-... python team_map.py --litellm http://127.0.0.1:4000 --out teams.json

Then, in the Aegis configuration:

    claimGroups:
      - claim: /act/sub
        mapFile: teams.json

Aegis reads the file at startup, so restart the gateway after the file changes.

A team is left out, and named on stderr, when its alias is not a plain name (letters, digits, dot,
underscore, hyphen) or when its alias starts with a prefix given with --skip-prefix. Nothing is
guessed: a team without a usable alias gets no group.

Two teams with the same alias are an error. Nothing is written and the exit status is 1, because
leaving both out would take the group away from a project that had it.

The admin key is sent only to the address given with --litellm: the URL must be https, or http on
a loopback address, and a redirect is not followed.
"""

import argparse
import ipaddress
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request

PLAIN_NAME = re.compile(r"^[A-Za-z0-9._-]{1,128}$")
DUPLICATE_ALIAS = "alias is used by"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    """The default handler copies the Authorization header to wherever a redirect points."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def base_url_problem(base_url):
    """None when the admin key may be sent to this URL, else the reason it may not."""
    try:
        parts = urllib.parse.urlsplit(base_url)
        host = parts.hostname
    except ValueError:
        return "--litellm is not a URL"
    if not host:
        return "--litellm is not a URL with a host"
    if parts.scheme == "https":
        return None
    if parts.scheme == "http" and is_loopback(host):
        return None
    return "--litellm must be https, or http on a loopback address: the admin key is not sent in clear text"


def is_loopback(host):
    if host.lower() == "localhost":
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def fetch_teams(base_url, key, timeout=15):
    problem = base_url_problem(base_url)
    if problem:
        raise ValueError(problem)
    req = urllib.request.Request(
        base_url.rstrip("/") + "/team/list", headers={"Authorization": "Bearer " + key}
    )
    # A redirect is an error (HTTPError), not a second request that carries the key.
    with urllib.request.build_opener(NoRedirect).open(req, timeout=timeout) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    if isinstance(data, dict):  # some versions wrap the list
        data = data.get("teams") or data.get("data") or []
    if not isinstance(data, list):
        raise ValueError("/team/list did not return a list of teams")
    return data


def build_map(teams, prefix, skip_prefixes):
    """Returns (map, skipped) where skipped is a list of (team id, alias, reason)."""
    by_alias = {}
    skipped = []
    for team in teams:
        if not isinstance(team, dict):
            continue
        team_id = team.get("team_id")
        alias = team.get("team_alias")
        if not isinstance(team_id, str) or not team_id or any(c.isspace() for c in team_id):
            skipped.append((str(team_id), str(alias), "no usable team id"))
        elif not isinstance(alias, str) or not alias:
            skipped.append((team_id, str(alias), "no alias"))
        elif any(alias.startswith(p) for p in skip_prefixes):
            skipped.append((team_id, alias, "alias starts with a skipped prefix"))
        elif not PLAIN_NAME.match(alias):
            skipped.append((team_id, alias, "alias is not a plain name"))
        else:
            by_alias.setdefault(alias, []).append(team_id)
    out = {}
    for alias in sorted(by_alias):
        ids = by_alias[alias]
        if len(ids) > 1:
            # Two teams with one alias would both become the same project. Neither is mapped,
            # and main() treats it as an error.
            for team_id in ids:
                skipped.append((team_id, alias, "%s %d teams" % (DUPLICATE_ALIAS, len(ids))))
            continue
        out[ids[0]] = prefix + alias
    return out, skipped


def main():
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--litellm", default="http://127.0.0.1:4000", help="base URL of the LiteLLM proxy")
    p.add_argument("--key-env", default="LITELLM_MASTER_KEY", help="environment variable holding an admin key")
    p.add_argument("--prefix", default="project:", help="group prefix put before the team alias")
    p.add_argument("--skip-prefix", action="append", default=[], help="leave out teams whose alias starts with this")
    p.add_argument("--out", required=True, help="file to write")
    a = p.parse_args()
    key = os.environ.get(a.key_env)
    if not key:
        sys.exit("%s is not set" % a.key_env)
    if not a.prefix or any(c.isspace() for c in a.prefix):
        sys.exit("--prefix must be set and hold no whitespace")
    try:
        teams = fetch_teams(a.litellm, key)
    except (urllib.error.URLError, ValueError, OSError) as e:
        sys.exit("could not read the team list: %s" % e)
    mapping, skipped = build_map(teams, a.prefix, a.skip_prefix)
    for team_id, alias, reason in skipped:
        print("left out %s (%s): %s" % (team_id, alias, reason), file=sys.stderr)
    duplicates = sorted({alias for _, alias, reason in skipped if reason.startswith(DUPLICATE_ALIAS)})
    if duplicates:
        # Writing the map without them would take the group away from a project that had it.
        sys.exit(
            "error: more than one team has the alias %s; nothing was written. Give each team its own "
            "alias in LiteLLM and run this again" % ", ".join(duplicates)
        )
    if not mapping:
        sys.exit("no team has a usable alias; nothing was written (Aegis refuses an empty map)")
    tmp = a.out + ".tmp"
    with open(tmp, "w", encoding="utf-8", newline="\n") as f:
        json.dump(mapping, f, indent=2, sort_keys=True)
        f.write("\n")
    os.replace(tmp, a.out)
    print("wrote %d teams to %s" % (len(mapping), a.out))


if __name__ == "__main__":
    main()
