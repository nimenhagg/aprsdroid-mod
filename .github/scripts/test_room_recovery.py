"""Run only with debug and debug.test APKs installed on a dedicated test target."""
import os
import subprocess
import time
import uuid

ADB = os.environ.get("ADB", "adb")
PACKAGE = "me.nimenhagg.aprsdroidic705mod.debug"
RUNNER = PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"


def run(step):
    token = str(uuid.uuid4())
    args = [ADB, "shell", "am", "instrument", "-w", "-e", "class",
            "org.aprsdroid.app.RoomRecoveryTest", "-e", "recoveryFixture", token,
            "-e", "recoveryStep"]
    proc = subprocess.Popen([*args, step, RUNNER], stdout=subprocess.PIPE, text=True)
    deadline = time.monotonic() + 110
    while time.monotonic() < deadline and proc.poll() is None:
        marker = subprocess.run([ADB, "shell", "run-as", PACKAGE, "cat",
                                 "files/recovery-" + token + ".db"], capture_output=True, text=True)
        if marker.stdout.strip() == "ready":
            subprocess.run([ADB, "shell", "am", "force-stop", PACKAGE], check=True)
            proc.communicate(timeout=30)
            break
        time.sleep(0.5)
    else:
        raise RuntimeError(f"{step} did not reach the stop point: {proc.communicate(timeout=30)[0]}")
    result = subprocess.check_output([*args, "verify", RUNNER], text=True, timeout=120)
    print(step, result)
    if "OK (1 test)" not in result:
        raise RuntimeError(f"{step} recovery failed")


if __name__ == "__main__":
    run("wal")
    run("copy")
