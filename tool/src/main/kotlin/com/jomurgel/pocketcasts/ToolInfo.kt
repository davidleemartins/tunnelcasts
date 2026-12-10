package com.jomurgel.pocketcasts

// The SDK doesn't hand tools their own package info, so these are kept here.
// ToolInfoTest fails if they drift from tool/lighttool.toml.
const val TOOL_NAME = "Tunnelcasts"
const val TOOL_VERSION = "0.2.1"

/** Sent with every request, so the servers can tell this tool apart from Pocket Casts' own apps. */
const val USER_AGENT = "$TOOL_NAME/$TOOL_VERSION (Light Phone tool; +https://github.com/jomurgel/light-pocketcasts)"

const val NOT_AFFILIATED = "Not affiliated with Pocket Casts or Automattic."
