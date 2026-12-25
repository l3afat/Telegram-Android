"""Adapts the checked-out sources to a personal arm64 build. Runs only in CI; the changes are never committed.

Needs TELEGRAM_API_ID, TELEGRAM_API_HASH and GOOGLE_SERVICES_JSON in the environment. Never prints their values.
"""
import json
import os
import re
import sys
from pathlib import Path

APP_PACKAGE = os.environ["APP_PACKAGE"]
APP_LABEL = os.environ["APP_LABEL"]
ABI = os.environ["ABI"]


def replace(path, old, new):
    file = Path(path)
    text = file.read_text(encoding="utf-8")
    count = text.count(old)
    if count != 1:
        sys.exit(f"{path}: expected one match of {old!r}, found {count}")
    file.write_text(text.replace(old, new), encoding="utf-8")


api_id = os.environ.get("TELEGRAM_API_ID", "").strip()
api_hash = os.environ.get("TELEGRAM_API_HASH", "").strip()
if not re.fullmatch(r"[0-9]+", api_id):
    sys.exit("Secret TELEGRAM_API_ID is missing or is not a number")
if not re.fullmatch(r"[0-9a-fA-F]{32}", api_hash):
    sys.exit("Secret TELEGRAM_API_HASH is missing or is not 32 hexadecimal characters")

build_vars = "TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java"
replace(build_vars, "APP_ID = 4;", f"APP_ID = {api_id};")
replace(build_vars, '"014b35b6184100b085b0d0572f9b5103"', f'"{api_hash}"')
# Both work only with the official app ids (see the comment in BuildVars).
replace(build_vars, "SUPPORTS_PASSKEYS = true", "SUPPORTS_PASSKEYS = false")
replace(build_vars, "SUPPORTS_FPNV = true", "SUPPORTS_FPNV = false")

# Own package and launcher name, so that the app installs next to the official one.
replace("gradle.properties", "APP_PACKAGE=org.telegram.messenger\n", f"APP_PACKAGE={APP_PACKAGE}\n")
replace(
    "TMessagesProj/config/release/AndroidManifest_SDK23.xml",
    'android:label="@string/AppName"',
    f'android:label="{APP_LABEL}"',
)

# Own Firebase project: Google gives no push token to this package under the official app's project.
try:
    services = json.loads(os.environ.get("GOOGLE_SERVICES_JSON", ""))
    packages = [c["client_info"]["android_client_info"]["package_name"] for c in services["client"]]
except (ValueError, KeyError, TypeError):
    # No details: the exception text could quote the secret.
    sys.exit("Secret GOOGLE_SERVICES_JSON is missing or is not a google-services.json file")
if APP_PACKAGE not in packages:
    sys.exit(f"Secret GOOGLE_SERVICES_JSON has no Android app {APP_PACKAGE}")
Path("TMessagesProj_App/google-services.json").write_text(json.dumps(services, indent=2), encoding="utf-8")

# One ABI, in the library that builds the native code and in the app.
replace(
    "TMessagesProj/build.gradle",
    "    defaultConfig {\n        minSdk 23\n",
    f'    defaultConfig {{\n        minSdk 23\n        ndk {{ abiFilters "{ABI}" }}\n',
)
app_gradle = Path("TMessagesProj_App/build.gradle")
text = app_gradle.read_text(encoding="utf-8")
text, count = re.subn(r"abiFilters .*", f'abiFilters "{ABI}"', text)
if count != 2:
    sys.exit(f"{app_gradle}: expected two abiFilters lines, found {count}")
app_gradle.write_text(text, encoding="utf-8")

print("Sources prepared")
