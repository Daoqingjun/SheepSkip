package com.google.android.accessibility.selecttospeak

import com.sheepskip.app.PureCompanionService

/**
 * Companion entry point; the component name follows the same Google-style path as the main
 * service and GKD's companion. Lifecycle, gating and all behaviour stay in PureCompanionService.
 */
class SelectToSpeakServiceCompanion : PureCompanionService()
