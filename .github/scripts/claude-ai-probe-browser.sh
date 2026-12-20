#!/bin/sh
# The probe's browser: Claude Code opens its sign-in URL with it, and the probe reads the URL back
printf '%s\n' "$1" >> "$PROBE_BROWSER_FILE"
