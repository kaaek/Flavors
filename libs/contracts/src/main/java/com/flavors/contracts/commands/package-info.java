/**
 * Versioned command payloads, campaign to payment (money-flow design section 3.2). A command carries the full intended
 * money outcome and the campaign's {@code campaignVersion}, so payment can drop a stale or repeated one safely.
 * A published version is never edited; a breaking change adds a new version next to it.
 */
package com.flavors.contracts.commands;
