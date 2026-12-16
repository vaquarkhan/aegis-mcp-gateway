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
"""Compatibility matrix: run the conformance tests of this folder against several LiteLLM versions.

For each version it creates one isolated Python environment with uv under a work folder, installs
litellm[proxy] at exactly that version, runs the tests against it, and keeps the output. There are
two tests, chosen with --mode:

    header   conformance.py: LiteLLM forwards headers that name the user (the default)
    signed   signed_conformance.py: LiteLLM signs a token for each MCP request and Aegis verifies it
    both     the two, one after the other, for each version

It writes these files into the work folder:

    results.json          header path: every run, every check, the versions of what was used
    results.md            the same as one Markdown table
    results-signed.json   signed path: the same, one run without a database for each version, and
                          one with a database when --signed-database is given
    results-signed.md     the same as one Markdown table

A mode that is not run leaves its two files as they are.

Nothing is installed into the Python that runs this script or into any other existing
environment. An environment that is already complete is used again on the next run. One test
runs at a time, because the tests use fixed ports.

Usage (standard library only; needs uv on PATH or --uv, a JDK 17 or newer, and the gateway jar):

    python compat_matrix.py --aegis-jar <path>/aegis-gateway-2.0.0-SNAPSHOT-all.jar \
        --work-dir <folder> --mode both 1.105.0 1.113.2

    --use-env 1.105.0=<path>/venv   use an existing environment for that version; it is not changed
    --release-dates                 also ask PyPI, through uv, on which day each version was uploaded
    --tool-prefix auto              passed to the tests, for a proxy that names tools differently
    --signed-database               also run the signed path with database-backed keys and teams.
                                    The database comes from the DATABASE_URL environment variable.
                                    Where that value holds {version}, the version is put in with
                                    dots as underscores, so each release gets a database of its own
    --signed-use-env 1.105.0=<path> the environment for the run with a database. It must hold the
                                    prisma package with a generated client. This script does not
                                    install prisma and does not download a database engine

Exit code 0 when every version passes every check, 1 when one does not, 2 on a setup problem.
"""

import argparse
import datetime
import hashlib
import importlib.util
import json
import os
import pathlib
import platform
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time

HERE = pathlib.Path(__file__).resolve().parent
VERSION_PATTERN = re.compile(r"^[0-9]+(\.[0-9]+){1,3}([a-z0-9.\-]*)$")
READY_MARKER = ".compat-matrix-ready"


class SetupError(Exception):
    """The runner itself cannot work; nothing about a LiteLLM version was learned."""


# --------------------------------------------------------------------------- small helpers


def utc_now():
    return datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0)


def stamp(moment):
    return moment.strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def port_is_free(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.settimeout(0.5)
        return s.connect_ex(("127.0.0.1", port)) != 0


def busy_ports(ports):
    return [p for p in ports if not port_is_free(p)]


def wait_until_free(ports, seconds):
    deadline = time.time() + seconds
    while time.time() < deadline:
        if not busy_ports(ports):
            return True
        time.sleep(0.5)
    return not busy_ports(ports)


def kill_tree(process):
    """End a process and everything it started."""
    if process.poll() is not None:
        return
    if os.name == "nt":
        subprocess.run(
            ["taskkill", "/PID", str(process.pid), "/T", "/F"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )
    else:
        import signal

        try:
            os.killpg(os.getpgid(process.pid), signal.SIGTERM)
        except (ProcessLookupError, PermissionError):
            pass
    try:
        process.wait(timeout=20)
    except subprocess.TimeoutExpired:
        process.kill()


def run_logged(cmd, log_path, env, timeout, cwd=None):
    """Runs a command with its output in a log file. Returns the exit code, or None on a timeout."""
    popen_args = {}
    if os.name == "nt":
        popen_args["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP
    else:
        popen_args["start_new_session"] = True
    with open(log_path, "w", encoding="utf-8", errors="replace") as out:
        out.write("$ " + " ".join(str(c) for c in cmd) + "\n")
        out.flush()
        process = subprocess.Popen(
            [str(c) for c in cmd], cwd=cwd, env=env, stdout=out, stderr=subprocess.STDOUT, **popen_args
        )
        try:
            return process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            kill_tree(process)
            return None
        except BaseException:  # Ctrl+C included: never leave a proxy or a gateway behind
            kill_tree(process)
            raise


def capture(cmd, env=None, text_input=None, timeout=300):
    try:
        out = subprocess.run(
            [str(c) for c in cmd], env=env, input=text_input, capture_output=True, text=True, timeout=timeout, check=False
        )
    except (OSError, subprocess.TimeoutExpired) as e:
        return 1, "", str(e)
    return out.returncode, out.stdout, out.stderr


def tail(path, lines=12):
    try:
        text = pathlib.Path(path).read_text(encoding="utf-8", errors="replace")
    except OSError:
        return ""
    return "\n".join(text.splitlines()[-lines:])


def load_conformance(path):
    """Reads the constants of conformance.py (ports, reference version) without running it."""
    spec = importlib.util.spec_from_file_location("aegis_litellm_conformance", str(path))
    module = importlib.util.module_from_spec(spec)
    keep = sys.dont_write_bytecode
    sys.dont_write_bytecode = True  # leave no __pycache__ beside the recipe files
    try:
        spec.loader.exec_module(module)
    finally:
        sys.dont_write_bytecode = keep
    return module


# --------------------------------------------------------------------------- environments


def env_python(env_dir):
    env_dir = pathlib.Path(env_dir)
    for candidate in (env_dir / "Scripts" / "python.exe", env_dir / "bin" / "python", env_dir / "bin" / "python3"):
        if candidate.is_file():
            return candidate
    return None


def env_launcher(env_dir):
    env_dir = pathlib.Path(env_dir)
    for candidate in (env_dir / "Scripts" / "litellm.exe", env_dir / "bin" / "litellm"):
        if candidate.is_file():
            return candidate
    return None


def installed_versions(python):
    """The litellm, mcp and Python versions of an environment, read from its own metadata."""
    code = (
        "import importlib.metadata as m, json, platform\n"
        "def v(name):\n"
        "    try:\n"
        "        return m.version(name)\n"
        "    except m.PackageNotFoundError:\n"
        "        return None\n"
        "print(json.dumps({'litellm': v('litellm'), 'mcp': v('mcp'), 'prisma': v('prisma'),"
        " 'python': platform.python_version()}))\n"
    )
    code_rc, out, err = capture([python, "-c", code], timeout=120)
    if code_rc != 0:
        raise SetupError("could not read the installed versions with %s: %s" % (python, err.strip()[:300]))
    return json.loads(out.strip().splitlines()[-1])


class Environments:
    """Creates and reuses one uv environment per LiteLLM version under <work>/envs."""

    def __init__(self, uv, work_dir, python_request, allow_python_download, logs_dir):
        self.uv = uv
        self.root = work_dir / "envs"
        self.logs_dir = logs_dir
        self.python_request = python_request
        self.env = dict(os.environ)
        # Everything uv downloads stays under the work folder, so deleting the folder removes it all.
        self.env["UV_CACHE_DIR"] = str(work_dir / "uv-cache")
        self.env.pop("VIRTUAL_ENV", None)
        if not allow_python_download:
            self.env["UV_PYTHON_DOWNLOADS"] = "never"  # use an interpreter that is already installed

    def folder(self, version):
        return self.root / ("litellm-" + version)

    def ensure(self, version):
        """Returns (environment folder, 'reused' or 'created'). Raises SetupError when uv fails."""
        folder = self.folder(version)
        marker = folder / READY_MARKER
        python = env_python(folder)
        if marker.is_file() and python is not None and env_launcher(folder) is not None:
            if installed_versions(python).get("litellm") == version:
                return folder, "reused"
        if folder.exists():
            # An interrupted or mismatched install. This folder is the runner's own; build it again.
            shutil.rmtree(folder, ignore_errors=True)
            if folder.exists():
                raise SetupError("could not remove the incomplete environment " + str(folder))
        self.root.mkdir(parents=True, exist_ok=True)
        log = self.logs_dir / ("install-" + version + ".log")
        venv_cmd = [self.uv, "venv", folder]
        if self.python_request:
            venv_cmd += ["--python", self.python_request]
        if run_logged(venv_cmd, log, self.env, 600) != 0:
            raise SetupError("uv venv failed for %s; see %s\n%s" % (version, log, tail(log)))
        python = env_python(folder)
        if python is None:
            raise SetupError("uv venv left no interpreter in " + str(folder))
        install_log = self.logs_dir / ("install-" + version + "-packages.log")
        install_cmd = [self.uv, "pip", "install", "--python", python, "litellm[proxy]==" + version]
        if run_logged(install_cmd, install_log, self.env, 3600) != 0:
            raise SetupError("uv pip install failed for %s; see %s\n%s" % (version, install_log, tail(install_log)))
        if env_launcher(folder) is None:
            raise SetupError("the install of %s left no litellm launcher in %s" % (version, folder))
        found = installed_versions(python).get("litellm")
        if found != version:
            raise SetupError("asked for litellm %s, the environment holds %s" % (version, found))
        marker.write_text(version + "\n", encoding="utf-8")
        return folder, "created"

    def upload_day(self, version):
        """The UTC day PyPI received this version, found by bisecting uv's --exclude-newer."""

        def resolves(day):
            code, out, _ = capture(
                [self.uv, "pip", "compile", "-", "--no-deps", "--no-header", "--no-annotate", "-q",
                 "--exclude-newer", day.isoformat() + "T23:59:59Z"],
                env=self.env,
                text_input="litellm==%s\n" % version,
            )
            return code == 0 and ("litellm==" + version) in out

        low = datetime.date(2023, 1, 1)
        high = utc_now().date() + datetime.timedelta(days=1)
        if not resolves(high) or resolves(low):
            return None
        while (high - low).days > 1:
            middle = low + (high - low) // 2
            if resolves(middle):
                high = middle
            else:
                low = middle
        return high.isoformat()


# --------------------------------------------------------------------------- one version


def new_row(version, env_dir, env_source):
    return {
        "litellm": version,
        "environment": str(env_dir),
        "environment_source": env_source,
        "tested_at": stamp(utc_now()),
        "status": "setup-problem",
        "checks_total": 0,
        "checks_passed": 0,
        "failed_checks": [],
        "note": "",
    }


def run_version(version, env_dir, env_source, args, ports, runs_dir, logs_dir, conformance_path):
    """Runs conformance.py once against one environment and returns the row for results.json."""
    return run_test(
        new_row(version, env_dir, env_source),
        conformance_path,
        ["--allow-other-version"],
        {},
        env_dir,
        args,
        ports,
        runs_dir / version,
        logs_dir / ("conformance-" + version + ".log"),
        "conformance-result.json",
        args.timeout,
    )


def has_prisma_client(python):
    """True when LiteLLM can use a database from this environment: prisma with a generated client."""
    code, _, _ = capture([python, "-c", "import prisma.client, prisma.models"], timeout=120)
    return code == 0


def database_url_for(version):
    """DATABASE_URL of the caller, with {version} filled in so that each release has its own database."""
    return (os.environ.get("DATABASE_URL") or "").replace("{version}", version.replace(".", "_").replace("-", "_"))


def run_signed(version, env_dir, env_source, with_database, args, ports, runs_dir, logs_dir, script_path):
    """Runs signed_conformance.py once and returns the row for results-signed.json."""
    label = "with-database" if with_database else "without-database"
    row = new_row(version, env_dir, env_source)
    row["path"] = "signed"
    row["database"] = with_database
    extra, extra_env, timeout = [], {}, args.timeout
    if with_database:
        python = env_python(env_dir)
        if python is None or not has_prisma_client(python):
            # Nothing is installed or downloaded to make this run possible. The run without a
            # database of the same version stands, and this row says what was not covered.
            row["status"] = "not-run"
            row["note"] = (
                "no prisma package with a generated client in the environment, so database-backed keys and teams"
                " were not tested for this version"
            )
            return row
        extra = ["--with-database"]
        extra_env = {"DATABASE_URL": database_url_for(version)}
        timeout = args.timeout * 2  # the proxy prepares an empty database before it answers
    return run_test(
        row,
        script_path,
        extra,
        extra_env,
        env_dir,
        args,
        ports,
        runs_dir / (version + "-" + label),
        logs_dir / ("signed-%s-%s.log" % (version, label)),
        "signed-result.json",
        timeout,
    )


def run_test(row, script_path, extra_args, extra_env, env_dir, args, ports, run_dir, log, result_name, timeout):
    """Runs one test script once against one environment and fills in its row."""
    started = utc_now()
    version = row["litellm"]
    script_name = pathlib.Path(script_path).name
    python = env_python(env_dir)
    launcher = env_launcher(env_dir)
    if python is None or launcher is None:
        row["note"] = "no python interpreter or litellm launcher in " + str(env_dir)
        return row
    versions = installed_versions(python)
    row["mcp_sdk"] = versions.get("mcp")
    row["python"] = versions.get("python")
    if versions.get("prisma"):
        row["prisma"] = versions.get("prisma")
    if versions.get("litellm") != version:
        row["note"] = "the environment holds litellm %s, not %s" % (versions.get("litellm"), version)
        return row

    busy = busy_ports(ports)
    if busy:
        row["note"] = "ports in use before the run: " + ", ".join(str(p) for p in busy)
        return row

    if run_dir.exists():
        shutil.rmtree(run_dir, ignore_errors=True)
    run_dir.mkdir(parents=True, exist_ok=True)
    result_file = run_dir / result_name
    env = dict(os.environ)
    env["PYTHONUTF8"] = "1"
    env["LITELLM_LOCAL_MODEL_COST_MAP"] = "True"  # LiteLLM reads its bundled price list and does not fetch one
    # Only the signed run with a database gets one. LiteLLM would read DATABASE_URL from the
    # environment by itself, and the header path and the run without a database must not use it.
    env.pop("DATABASE_URL", None)
    env.update(extra_env)  # never written to the log or to a result file
    cmd = [
        sys.executable, script_path,
        "--aegis-jar", args.aegis_jar,
        "--litellm", launcher,
        "--java", args.java,
        "--run-dir", run_dir,
        "--result-file", result_file,
    ] + list(extra_args)
    if args.tool_prefix:
        cmd += ["--tool-prefix", args.tool_prefix]
    code = run_logged(cmd, log, env, timeout)
    row["exit_code"] = code
    row["conformance_log"] = str(log)
    row["run_dir"] = str(run_dir)
    row["duration_seconds"] = int((utc_now() - started).total_seconds())
    row["ports_free_after"] = wait_until_free(ports, 30)

    result = None
    if result_file.is_file():
        try:
            result = json.loads(result_file.read_text(encoding="utf-8"))
        except ValueError:
            result = None
    if code is None:
        row["status"] = "timeout"
        row["note"] = "%s did not finish within %d s and was stopped" % (script_name, timeout)
    elif result is None or not result.get("checks"):
        row["status"] = "setup-problem"
        problem = (result or {}).get("setup_problem")
        row["note"] = problem or ("%s exit code %s; last lines: %s" % (script_name, code, tail(log, 4)))
    else:
        checks = result["checks"]
        failed = [c["name"] for c in checks if not c["ok"]]
        row["checks_total"] = len(checks)
        row["checks_passed"] = len(checks) - len(failed)
        row["failed_checks"] = failed
        row["checks"] = checks
        row["status"] = "pass" if not failed and code == 0 else "fail"
        row["observed"] = result.get("observed") or {}
        row["tool_prefix_option"] = result.get("tool_prefix_option")
    if not row["ports_free_after"]:
        row["note"] = (row["note"] + " " if row["note"] else "") + "ports still in use after the run: " + ", ".join(
            str(p) for p in busy_ports(ports)
        )
    return row


# --------------------------------------------------------------------------- output


def cell(text):
    return str(text).replace("|", "\\|").replace("\n", " ").strip() or " "


def markdown(report):
    lines = [
        "| LiteLLM | Uploaded to PyPI | Checks passed | Result | Tested (UTC) | MCP SDK | Python | Notes |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for row in report["versions"]:
        notes = []
        observed = row.get("observed") or {}
        if observed.get("tool_prefix") is not None:
            notes.append("tool prefix `%s`" % observed["tool_prefix"])
        if observed.get("mcp_protocol_versions"):
            notes.append("MCP revision " + ", ".join(observed["mcp_protocol_versions"]))
        if row.get("environment_source") == "existing":
            notes.append("existing environment")
        if row["failed_checks"]:
            notes.append("failed: " + "; ".join(row["failed_checks"]))
        if row.get("note"):
            notes.append(row["note"])
        lines.append(
            "| "
            + " | ".join(
                cell(c)
                for c in (
                    row["litellm"],
                    row.get("uploaded") or "not looked up",
                    "%d of %d" % (row["checks_passed"], row["checks_total"]),
                    row["status"],
                    row["tested_at"],
                    row.get("mcp_sdk") or "unknown",
                    row.get("python") or "unknown",
                    "; ".join(notes) or "none",
                )
            )
            + " |"
        )
    header = [
        "Produced by compat_matrix.py at %s on %s." % (report["generated_at"], report["host"]["platform"]),
        "Gateway jar: %s (sha256 %s)." % (report["aegis_jar"]["name"], report["aegis_jar"]["sha256"][:16]),
        "",
    ]
    return "\n".join(header + lines) + "\n"


def token_note(label, token):
    """One note about a token LiteLLM signed. A team id is not printed: it differs on every run."""
    if not token:
        return None
    team = (token.get("act") or {}).get("sub")
    team_text = "`%s`" % team if team == "litellm-proxy" else "a team id"
    return "%s token: sub `%s`, act.sub %s, %s s" % (label, token.get("sub"), team_text, token.get("lifetime_seconds"))


def markdown_signed(report):
    lines = [
        "| LiteLLM | Database | Checks passed | Result | Tested (UTC) | Notes |",
        "| --- | --- | --- | --- | --- | --- |",
    ]
    for row in report["versions"]:
        notes = []
        observed = row.get("observed") or {}
        notes.append(token_note("database key" if row.get("database") else "admin key", observed.get("token")))
        notes.append(token_note("admin key", observed.get("admin_key_token")))
        if "requests_without_token" in observed:
            notes.append(
                "requests without a token: %d at startup, %d during the checks"
                % (len(observed["requests_without_token"]), len(observed.get("requests_without_token_later") or []))
            )
        if observed.get("requests_with_token") is not None:
            notes.append("%d signed requests" % observed["requests_with_token"])
        if row.get("database") and row.get("prisma"):
            notes.append("prisma " + row["prisma"])
        if row.get("environment_source") == "existing":
            notes.append("existing environment")
        if row["failed_checks"]:
            notes.append("failed: " + "; ".join(row["failed_checks"]))
        if row.get("note"):
            notes.append(row["note"])
        lines.append(
            "| "
            + " | ".join(
                cell(c)
                for c in (
                    row["litellm"],
                    "with" if row.get("database") else "without",
                    "%d of %d" % (row["checks_passed"], row["checks_total"]),
                    row["status"],
                    row["tested_at"],
                    "; ".join(n for n in notes if n) or "none",
                )
            )
            + " |"
        )
    header = [
        "Signed path. Produced by compat_matrix.py at %s on %s." % (report["generated_at"], report["host"]["platform"]),
        "Gateway jar: %s (sha256 %s)." % (report["aegis_jar"]["name"], report["aegis_jar"]["sha256"][:16]),
        "",
    ]
    return "\n".join(header + lines) + "\n"


def write_text(path, text):
    temporary = pathlib.Path(str(path) + ".tmp")
    temporary.write_text(text, encoding="utf-8", newline="\n")
    os.replace(temporary, path)


# --------------------------------------------------------------------------- main


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("versions", nargs="+", help="LiteLLM versions, for example 1.105.0 1.113.2")
    parser.add_argument("--aegis-jar", required=True, help="aegis-gateway-<version>-all.jar")
    parser.add_argument(
        "--work-dir",
        default=str(pathlib.Path(tempfile.gettempdir()) / "aegis-litellm-compat"),
        help="where environments, the uv cache, logs and results go (default: a folder in the temp dir)",
    )
    parser.add_argument("--uv", default=os.environ.get("UV") or "uv", help="the uv executable")
    parser.add_argument("--java", default="java")
    parser.add_argument("--python", help="the Python uv should use for new environments, for example 3.13")
    parser.add_argument(
        "--allow-python-download",
        action="store_true",
        help="let uv download a Python when none fits (off: only an installed interpreter is used)",
    )
    parser.add_argument(
        "--use-env",
        action="append",
        default=[],
        metavar="VERSION=PATH",
        help="an existing environment that already holds this version; it is used as it is",
    )
    parser.add_argument("--release-dates", action="store_true", help="look up the PyPI upload day of each version")
    parser.add_argument("--timeout", type=int, default=900, help="seconds allowed for one conformance run")
    parser.add_argument("--tool-prefix", help="passed to the tests; see --tool-prefix of conformance.py")
    parser.add_argument("--conformance", default=str(HERE / "conformance.py"))
    parser.add_argument(
        "--mode",
        choices=("header", "signed", "both"),
        default="header",
        help="header: conformance.py (the default). signed: signed_conformance.py. both: the two, for each version",
    )
    parser.add_argument(
        "--signed-database",
        action="store_true",
        help="also run the signed path with database-backed keys and teams; the database is the one named by the"
        " DATABASE_URL environment variable, with {version} replaced for each version",
    )
    parser.add_argument(
        "--signed-use-env",
        action="append",
        default=[],
        metavar="VERSION=PATH",
        help="the environment for the signed run with a database: it must hold prisma with a generated client."
        " It is used as it is",
    )
    parser.add_argument("--signed-conformance", default=str(HERE / "signed_conformance.py"))
    return parser.parse_args()


def main():
    args = parse_args()
    try:
        versions = []
        for version in args.versions:
            for part in version.split(","):
                part = part.strip()
                if not part:
                    continue
                if not VERSION_PATTERN.match(part):
                    raise SetupError("not a version: " + part)
                if part not in versions:
                    versions.append(part)
        existing = {}
        for item in args.use_env:
            version, _, path = item.partition("=")
            if not path or version not in versions:
                raise SetupError("--use-env wants VERSION=PATH for one of the listed versions, got " + item)
            existing[version] = pathlib.Path(path).resolve()
        run_header = args.mode in ("header", "both")
        run_signed_path = args.mode in ("signed", "both")
        signed_existing = {}
        for item in args.signed_use_env:
            version, _, path = item.partition("=")
            if not path or version not in versions:
                raise SetupError("--signed-use-env wants VERSION=PATH for one of the listed versions, got " + item)
            signed_existing[version] = pathlib.Path(path).resolve()
        if (args.signed_database or signed_existing) and not run_signed_path:
            raise SetupError("--signed-database and --signed-use-env belong to --mode signed or --mode both")
        if args.signed_database and not os.environ.get("DATABASE_URL"):
            raise SetupError("--signed-database needs the DATABASE_URL environment variable")
        if signed_existing and not args.signed_database:
            raise SetupError("--signed-use-env names the environment for the run with a database; add --signed-database")

        jar = pathlib.Path(args.aegis_jar).resolve()
        if not jar.is_file():
            raise SetupError("no such jar: " + str(jar))
        args.aegis_jar = str(jar)  # conformance.py starts Java in its run folder
        conformance_path = pathlib.Path(args.conformance).resolve()
        if not conformance_path.is_file():
            raise SetupError("no such file: " + str(conformance_path))
        conformance = load_conformance(conformance_path)
        ports = (conformance.BACKEND_PORT, conformance.AEGIS_PORT, conformance.LITELLM_PORT)
        signed_path = pathlib.Path(args.signed_conformance).resolve()
        if run_signed_path and not signed_path.is_file():
            raise SetupError("no such file: " + str(signed_path))

        work_dir = pathlib.Path(args.work_dir).resolve()
        logs_dir = work_dir / "logs"
        runs_dir = work_dir / "runs"
        signed_runs_dir = work_dir / "runs-signed"
        for folder in (work_dir, logs_dir, runs_dir) + ((signed_runs_dir,) if run_signed_path else ()):
            folder.mkdir(parents=True, exist_ok=True)

        need_uv = args.release_dates or any(v not in existing for v in versions)
        uv_version = None
        if need_uv:
            code, out, err = capture([args.uv, "--version"], timeout=60)
            if code != 0:
                raise SetupError("uv is needed to create environments and was not found (%s). Pass --uv." % args.uv)
            uv_version = out.strip()
        code, out, err = capture([args.java, "-version"], timeout=60)
        if code != 0:
            raise SetupError("java was not found (%s). Pass --java." % args.java)
        java_version = ([l for l in (out + err).splitlines() if "version" in l.lower()] or ["unknown"])[0].strip()

        busy = busy_ports(ports)
        if busy:
            raise SetupError("ports in use: %s. The recipe's configuration files use fixed ports." % busy)
    except SetupError as e:
        print("SETUP PROBLEM: " + str(e))
        return 2

    environments = Environments(args.uv, work_dir, args.python, args.allow_python_download, logs_dir)
    dates_file = work_dir / "release-dates.json"
    dates = {}
    if dates_file.is_file():
        try:
            dates = json.loads(dates_file.read_text(encoding="utf-8"))
        except ValueError:
            dates = {}

    def new_report(names, folder):
        return {
            "generated_at": stamp(utc_now()),
            "host": {"platform": platform.platform(), "runner_python": platform.python_version()},
            "uv": uv_version,
            "java": java_version,
            "aegis_jar": {"name": jar.name, "sha256": sha256_of(jar)},
            "recipe_files": {name: sha256_of(folder / name) for name in names if (folder / name).is_file()},
            "reference_version": getattr(conformance, "TESTED_LITELLM", None),
            "ports": list(ports),
            "work_dir": str(work_dir),
            "versions": [],
        }

    report = new_report(("conformance.py", "litellm-config.yaml", "aegis-litellm.yaml"), conformance_path.parent)
    signed_report = new_report(("signed_conformance.py", "conformance.py", "team_map.py"), signed_path.parent)
    signed_report["path"] = "signed"

    def save():
        if run_header:
            write_text(work_dir / "results.json", json.dumps(report, indent=2) + "\n")
            write_text(work_dir / "results.md", markdown(report))
        if run_signed_path:
            write_text(work_dir / "results-signed.json", json.dumps(signed_report, indent=2) + "\n")
            write_text(work_dir / "results-signed.md", markdown_signed(signed_report))

    def problem_row(version, error):
        return {
            "litellm": version,
            "environment": str(existing.get(version, environments.folder(version))),
            "environment_source": "none",
            "tested_at": stamp(utc_now()),
            "status": "install-problem",
            "checks_total": 0,
            "checks_passed": 0,
            "failed_checks": [],
            "note": " ".join(str(error).split())[:400],
        }

    def announce(label, row):
        print(
            "   %s%s: %d of %d checks passed%s"
            % (label, row["status"], row["checks_passed"], row["checks_total"], (" (" + row["note"] + ")") if row["note"] else ""),
            flush=True,
        )
        for name in row["failed_checks"]:
            print("   FAIL  " + name, flush=True)

    interrupted = False
    try:
        for version in versions:
            print("== LiteLLM %s" % version, flush=True)
            env_dir = source = None
            try:
                if version in existing:
                    env_dir, source = existing[version], "existing"
                else:
                    print("   environment: creating or reusing (uv)", flush=True)
                    env_dir, source = environments.ensure(version)
                problem = None
            except SetupError as e:
                problem = e
            if args.release_dates and version not in dates:
                found = environments.upload_day(version)
                if found:
                    dates[version] = found
                    write_text(dates_file, json.dumps(dates, indent=2, sort_keys=True) + "\n")
            if run_header:
                if problem is None:
                    row = run_version(version, env_dir, source, args, ports, runs_dir, logs_dir, conformance_path)
                else:
                    row = problem_row(version, problem)
                if args.release_dates:
                    row["uploaded"] = dates.get(version)
                report["versions"].append(row)
                save()
                announce("header path, " if run_signed_path else "", row)
            if run_signed_path:
                modes = [False] + ([True] if args.signed_database else [])
                for with_database in modes:
                    label = "signed path %s a database, " % ("with" if with_database else "without")
                    if problem is not None:
                        row = problem_row(version, problem)
                        row["path"], row["database"] = "signed", with_database
                    elif with_database and version in signed_existing:
                        row = run_signed(
                            version, signed_existing[version], "existing", True, args, ports, signed_runs_dir, logs_dir,
                            signed_path,
                        )
                    else:
                        row = run_signed(
                            version, env_dir, source, with_database, args, ports, signed_runs_dir, logs_dir, signed_path
                        )
                    signed_report["versions"].append(row)
                    save()
                    announce(label, row)
    except KeyboardInterrupt:
        interrupted = True
        print("interrupted; the run that was in progress has been stopped", flush=True)

    for one in (report, signed_report):
        one["generated_at"] = stamp(utc_now())
        one["ports_free_at_end"] = not busy_ports(ports)
    save()
    print("")
    if run_header:
        print(markdown(report))
        print("Results: " + str(work_dir / "results.json"))
        print("Table:   " + str(work_dir / "results.md"))
    if run_signed_path:
        print(markdown_signed(signed_report))
        print("Results: " + str(work_dir / "results-signed.json"))
        print("Table:   " + str(work_dir / "results-signed.md"))
    print("Logs:    " + str(logs_dir) + " and, per version, " + str(runs_dir) + (" and " + str(signed_runs_dir) if run_signed_path else ""))
    statuses = [r["status"] for r in (report["versions"] if run_header else [])]
    statuses += [r["status"] for r in (signed_report["versions"] if run_signed_path else [])]
    if "fail" in statuses:
        return 1
    if interrupted or any(s != "pass" for s in statuses):
        return 2  # a run could not be made; nothing was learned from it
    return 0

if __name__ == "__main__":
    sys.exit(main())
