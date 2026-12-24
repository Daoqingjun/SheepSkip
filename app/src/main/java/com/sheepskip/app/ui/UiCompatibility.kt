package com.sheepskip.app.ui

/** Runtime rendering capabilities; never rewrite the user's appearance preference. */
internal object UiCompatibility {
    fun blurEnabled(sdk: Int, requested: Boolean): Boolean = requested && sdk >= 31
    fun glassEnabled(sdk: Int, requested: Boolean): Boolean = requested && sdk >= 33
}
