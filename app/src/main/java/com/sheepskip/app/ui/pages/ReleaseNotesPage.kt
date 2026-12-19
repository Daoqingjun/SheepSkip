package com.sheepskip.app.ui.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import com.sheepskip.app.ui.LSCard
import com.sheepskip.app.ui.SectionHeader
import com.sheepskip.app.ui.SubpageHeader
import com.sheepskip.app.ui.SubpageIntro
import com.sheepskip.app.ui.theme.LsSpace
import com.sheepskip.app.ui.theme.ls

@Composable
internal fun ReleaseNotesPage(onBack: () -> Unit) {
    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    SubpageHeader("更新日志", onBack, scroll) { top ->
        LazyColumn(
            Modifier.fillMaxSize().navigationBarsPadding(), state = scroll,
            contentPadding = PaddingValues(top = top, start = LsSpace.page, end = LsSpace.page, bottom = LsSpace.card),
            verticalArrangement = Arrangement.spacedBy(LsSpace.card)
        ) {
            item { SubpageIntro("本次更新与历次发布原文，按版本从新到旧排列。") }
            item { ReleaseNoteCard("本次更新", ReleaseNotes.currentBody) }
            items(ReleaseNotes.history, key = { it.version }) { note ->
                ReleaseNoteCard(note.version, note.body)
            }
        }
    }
}

@Composable
private fun ReleaseNoteCard(title: String, body: String) {
    Column {
        SectionHeader(title)
        Spacer(Modifier.height(LsSpace.groupAfter))
        LSCard { Text(body, fontSize = 13.sp, lineHeight = 20.sp, color = ls.textSecondary) }
    }
}
