package com.airlink.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airlink.group.GroupHost
import com.airlink.group.Member
import com.airlink.group.MemberStatus
import com.airlink.group.Stage
import com.airlink.transfer.TransferController

/** The host's side of a group: who has joined, what is being sent, and how far each one is. */
@Composable
internal fun Group(controller: TransferController, onSelect: () -> Unit) {
    val group by controller.group.state.collectAsStateWithLifecycle()
    val open = group.stage == Stage.Gathering || group.stage == Stage.Finished
    Header("Group send", "${group.members.size} of ${GroupHost.MAX} joined")
    if (group.members.size < GroupHost.MAX && open) {
        Card {
            Label(
                "Friends: touch the top of your phone to the top of this one. Dropped? Touch again.",
                15.sp, FontWeight.Bold, modifier = Modifier.fillMaxWidth(), align = TextAlign.Center,
            )
        }
    }
    group.members.forEach { member ->
        key(member.endpoint) { MemberCard(member, group.total) { controller.group.confirm(member.endpoint) } }
    }
    if (group.message.isNotEmpty()) Sub(group.message, align = TextAlign.Center)
    if (open) {
        val someone = group.members.any {
            it.status == MemberStatus.Ready || it.status == MemberStatus.Done || it.status == MemberStatus.Declined
        }
        if (group.files.isNotEmpty()) {
            Sub("${group.files.size} file(s) · ${fileSize(group.total)}", align = TextAlign.Center)
            val got = group.members.any { it.status == MemberStatus.Done }
            val missed = group.members.any {
                it.status == MemberStatus.Ready || it.status == MemberStatus.Declined
            }
            if (got && missed) Primary("Send to those who missed it") { controller.group.sendFiles(missedOnly = true) }
            if (someone) Primary("Send to everyone") { controller.group.sendFiles() }
            Secondary("Choose other files", onClick = onSelect)
        } else if (someone) {
            Primary("Select files", onClick = onSelect)
        }
        Secondary("End group", onClick = controller::stopGroup)
    } else {
        Sub(
            when (group.stage) {
                Stage.Preparing -> "Getting files ready…"
                Stage.Asking -> "Waiting for answers (up to 30 seconds)…"
                else -> "Sending to everyone who accepted…"
            },
            align = TextAlign.Center,
        )
        HoldButton("Hold to end group", controller::stopGroup)
    }
}

@Composable
private fun MemberCard(member: Member, total: Long, onConfirm: () -> Unit) {
    Card {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Avatar(member.name, member.avatar, 48.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Label(member.name, 16.sp, FontWeight.SemiBold, lines = 1)
                Sub(
                    when (member.status) {
                        MemberStatus.Linking -> "Linking…"
                        MemberStatus.Confirm -> "Code ${member.code} · check it matches"
                        MemberStatus.Ready -> "Joined"
                        MemberStatus.Asked -> "Asked to accept"
                        MemberStatus.Waiting -> "Accepted"
                        MemberStatus.Sending ->
                            "Receiving ${if (total > 0) member.bytes * 100 / total else 0}%"
                        MemberStatus.Done -> "Received ✓"
                        MemberStatus.Declined -> "Declined or didn't answer"
                        MemberStatus.Failed -> "Left before finishing"
                    },
                )
            }
        }
        if (member.status == MemberStatus.Sending && total > 0) Bar(member.bytes.toFloat() / total)
        if (member.status == MemberStatus.Confirm) Primary("Codes match", onClick = onConfirm)
    }
}
