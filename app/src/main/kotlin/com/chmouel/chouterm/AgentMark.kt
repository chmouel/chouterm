package com.chmouel.chouterm

import androidx.annotation.DrawableRes
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource

internal enum class AgentMark(@DrawableRes val drawable: Int, val label: String) {
    Codex(R.drawable.agent_codex, "Codex"),
    Claude(R.drawable.agent_claude, "Claude Code"),
    OpenCode(R.drawable.agent_opencode, "OpenCode"),
    Pi(R.drawable.agent_pi, "Pi"),
    Antigravity(R.drawable.agent_antigravity, "Antigravity")
}

internal fun agentMark(agent: String?): AgentMark? = when (agent?.trim()?.lowercase()) {
    "codex", "codex-raw" -> AgentMark.Codex
    "claude", "claude code", "claude-code" -> AgentMark.Claude
    "opencode" -> AgentMark.OpenCode
    "pi" -> AgentMark.Pi
    "agy", "antigravity", "antigravity-cli" -> AgentMark.Antigravity
    else -> null
}

@Composable
internal fun AgentIcon(mark: AgentMark, modifier: Modifier, describe: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val tint = when (mark) {
        AgentMark.Claude -> if (dark) Color(0xFFFFA581) else Color(0xFFAB4623)
        AgentMark.Codex -> if (dark) Color(0xFF89C7FF) else Color(0xFF155CB5)
        AgentMark.Antigravity -> colors.primary
        else -> colors.onSurface
    }
    Icon(painterResource(mark.drawable), if (describe) mark.label else null, modifier, tint)
}
