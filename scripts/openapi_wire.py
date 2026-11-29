"""Validate the staged bundle and call the very executable named in its binding."""

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import subprocess
import time


def run(*command, cwd, **kwargs):
    if os.name == "nt" and command[0] == "npm":
        npm = shutil.which("npm.cmd")
        if not npm:
            raise RuntimeError("Node.js npm.cmd is missing")
        command = (os.environ.get("COMSPEC", "cmd.exe"), "/d", "/c", npm, *command[1:])
    subprocess.run(command, cwd=cwd, check=True, timeout=120, **kwargs)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--framework", type=Path, required=True)
    parser.add_argument("--binary", type=Path, required=True)
    parser.add_argument("--release", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--environment", default="production")
    args = parser.parse_args()
    app = Path(__file__).resolve().parents[1]
    root = args.output.resolve()
    root.mkdir(parents=True, exist_ok=False)
    binary = args.binary.resolve()
    binder_path = args.framework / "tools/ci/openapi_bundle.py"
    spec = importlib.util.spec_from_file_location("openapi_bundle", binder_path)
    binder = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(binder)
    inventory = (args.release / "link-inventory.json").read_bytes()
    checksum = (args.release / "contract.sha256").read_text().strip()
    package = args.release / "contract.zip"
    document = binder.verify(package, inventory, checksum)
    observed = hashlib.sha256(binary.read_bytes()).hexdigest()
    if observed != json.loads(inventory)["executable"]["sha256"]:
        raise RuntimeError("Startup binary does not match the contract binding")
    for change in ("variant", "executable"):
        swapped = json.loads(inventory)
        if change == "variant":
            swapped["components"][0]["variant"] += "-swapped"
        else:
            swapped["executable"]["sha256"] = "0" * 64
        try:
            binder.verify(package, json.dumps(swapped).encode(), checksum)
        except ValueError:
            pass
        else:
            raise RuntimeError(f"Accepted mismatched {change}")

    shutil.copytree(app / "config", root / "config")
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        port = reservation.getsockname()[1]
    override = root / "config" / f"application.{args.environment}.conf"
    if override.exists():
        raise RuntimeError("The wire gate will not overwrite a real deployment profile")
    override.write_text(f'[server]\nhost = "127.0.0.1"\nport = {port}\n')
    (root / "openapi.json").write_bytes(document)
    environment = f"--env={args.environment}"
    run(str(binary), "export-openapi", "runtime-profile.json", environment, cwd=root)
    if (root / "runtime-profile.json").read_bytes() != document:
        raise RuntimeError("Application profile has drifted since the bundle was generated")
    redocly = ("npm", "exec", "--yes", "--package=@redocly/cli@2.84.0", "--", "redocly")
    run(*redocly, "lint", "openapi.json", "--extends=spec", cwd=root)
    run(*redocly, "generate-client", "openapi.json", "--output=client.ts",
        f"--server-url=http://127.0.0.1:{port}", cwd=root)
    run("npm", "exec", "--yes", "--package=typescript@5.9.3", "--", "tsc", "--strict",
        "--noEmitOnError", "--target", "es2022", "--module", "es2022", "client.ts", cwd=root)
    with (root / "server.log").open("w") as log:
        windows = os.name == "nt"
        process = subprocess.Popen([str(binary), environment], cwd=root, env=os.environ.copy(),
                                   stdout=log, stderr=subprocess.STDOUT,
                                   creationflags=subprocess.CREATE_NEW_PROCESS_GROUP if windows else 0)
        try:
            deadline = time.monotonic() + 20
            while True:
                if process.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("Neton release executable failed to listen")
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=1):
                        break
                except OSError:
                    time.sleep(0.1)
            run("node", "--input-type=module", "-e", """
                import assert from 'node:assert/strict';
                import * as client from './client.js';
                const operations = Object.keys(client).filter(key => /get.*api.*hello/i.test(key));
                assert.equal(operations.length, 1);
                const payload = await client[operations[0]]();
                assert.equal(payload.code, 0);
                assert.equal(payload.data.framework, 'Neton');
                assert.equal(payload.data.message, 'Welcome to Neton');
            """, cwd=root)
        finally:
            if process.poll() is None:
                process.send_signal(signal.CTRL_BREAK_EVENT if windows else signal.SIGTERM)
                try:
                    status = process.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
                    raise
                if status != 0:
                    raise RuntimeError(f"Neton did not shut down cleanly: {status}")
    print("NETON_PRODUCTION_OPENAPI_OK", checksum)


if __name__ == "__main__":
    main()
