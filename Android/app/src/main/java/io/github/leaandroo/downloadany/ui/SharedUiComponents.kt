package io.github.leaandroo.downloadany.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.leaandroo.downloadany.ui.theme.BorderDark
import io.github.leaandroo.downloadany.ui.theme.CardDark
import io.github.leaandroo.downloadany.ui.theme.InputDark
import io.github.leaandroo.downloadany.ui.theme.OnPillWhite
import io.github.leaandroo.downloadany.ui.theme.PillWhite
import io.github.leaandroo.downloadany.ui.theme.StatusGreen
import io.github.leaandroo.downloadany.ui.theme.StatusGreenBg
import io.github.leaandroo.downloadany.ui.theme.StatusGreenBorder
import io.github.leaandroo.downloadany.ui.theme.StatusRed
import io.github.leaandroo.downloadany.ui.theme.StatusRedBg
import io.github.leaandroo.downloadany.ui.theme.StatusRedBorder
import io.github.leaandroo.downloadany.ui.theme.SurfaceDark
import io.github.leaandroo.downloadany.ui.theme.TextMuted
import io.github.leaandroo.downloadany.ui.theme.TextPrimary
import io.github.leaandroo.downloadany.ui.theme.TextSecondary

@Composable
internal fun darkOutlinedTextFieldColors(): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
    errorTextColor = TextPrimary,
    focusedContainerColor = InputDark,
    unfocusedContainerColor = InputDark,
    errorContainerColor = InputDark,
    focusedBorderColor = PillWhite,
    unfocusedBorderColor = BorderDark,
    errorBorderColor = StatusRed,
    cursorColor = PillWhite,
)

@Composable
internal fun FeedbackBanner(
    isSuccess: Boolean,
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bgColor = if (isSuccess) StatusGreenBg else StatusRedBg
    val borderColor = if (isSuccess) StatusGreenBorder else StatusRedBorder
    val textColor = if (isSuccess) StatusGreen else StatusRed

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onDismiss() },
        shape = RoundedCornerShape(12.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = message,
                color = textColor,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Cerrar aviso",
                tint = textColor,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
internal fun RenameTextDialog(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    helperText: String? = null,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceDark,
        titleContentColor = TextPrimary,
        textContentColor = TextSecondary,
        title = {
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (helperText != null) {
                    Text(
                        text = helperText,
                        color = TextMuted,
                        fontSize = 12.sp,
                    )
                }
                OutlinedTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(text = placeholder, color = TextMuted) },
                    colors = darkOutlinedTextFieldColors(),
                    shape = RoundedCornerShape(12.dp),
                )
            }
        },
        confirmButton = {
            Surface(
                onClick = onConfirm,
                shape = RoundedCornerShape(10.dp),
                color = PillWhite,
            ) {
                Text(
                    text = "Guardar",
                    color = OnPillWhite,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = "Cancelar",
                    color = TextMuted,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        },
    )
}

@Composable
internal fun ErrorLogsDrawer(
    logs: List<String>,
    onClearLogs: (() -> Unit)? = null,
    showCardWrapper: Boolean = true,
    showLineCount: Boolean = true,
    resetKey: Any? = Unit,
    modifier: Modifier = Modifier,
) {
    if (logs.isEmpty()) return

    val clipboardManager = LocalClipboardManager.current
    var expanded by remember(resetKey) { mutableStateOf(false) }
    var copied by remember(resetKey) { mutableStateOf(false) }

    val content: @Composable () -> Unit = {
        Column(
            modifier = if (showCardWrapper) Modifier.padding(12.dp) else Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = if (onClearLogs != null) {
                    Arrangement.SpaceBetween
                } else {
                    Arrangement.spacedBy(8.dp)
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val toggleLabel = when {
                    expanded && showLineCount -> "Ocultar registro (${logs.size}) ▲"
                    expanded -> "Ocultar registro ▲"
                    showLineCount -> "Ver registro (${logs.size}) ▼"
                    else -> "Ver registro ▼"
                }
                val btnFontSize = if (showCardWrapper) 12.sp else 11.sp
                val btnPadH = if (showCardWrapper) 10.dp else 9.dp

                Surface(
                    onClick = { expanded = !expanded },
                    shape = RoundedCornerShape(8.dp),
                    color = SurfaceDark,
                    border = BorderStroke(1.dp, BorderDark),
                ) {
                    Text(
                        text = toggleLabel,
                        color = TextSecondary,
                        fontSize = btnFontSize,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = btnPadH, vertical = 6.dp),
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Surface(
                        onClick = {
                            clipboardManager.setText(AnnotatedString(logs.joinToString("\n")))
                            copied = true
                        },
                        shape = RoundedCornerShape(8.dp),
                        color = if (copied) PillWhite else SurfaceDark,
                        border = BorderStroke(1.dp, if (copied) PillWhite else BorderDark),
                    ) {
                        Text(
                            text = if (copied) "Copiado ✓" else "Copiar registro",
                            color = if (copied) OnPillWhite else TextSecondary,
                            fontSize = btnFontSize,
                            fontWeight = if (copied) FontWeight.SemiBold else FontWeight.Normal,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = btnPadH, vertical = 6.dp),
                        )
                    }

                    if (expanded && onClearLogs != null) {
                        Surface(
                            onClick = {
                                expanded = false
                                copied = false
                                onClearLogs()
                            },
                            shape = RoundedCornerShape(8.dp),
                            color = SurfaceDark,
                            border = BorderStroke(1.dp, BorderDark),
                        ) {
                            Text(
                                text = "Limpiar",
                                color = TextMuted,
                                fontSize = btnFontSize,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = btnPadH, vertical = 6.dp),
                            )
                        }
                    }
                }
            }

            AnimatedVisibility(visible = expanded) {
                val recentLogs = remember(logs) { logs.takeLast(80) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = if (showCardWrapper) 180.dp else 170.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(InputDark)
                        .border(1.dp, Color(0xFF1F1F1F), RoundedCornerShape(10.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    recentLogs.forEach { line ->
                        Text(
                            text = line,
                            color = Color(0xFF9A9A9A),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 15.sp,
                        )
                    }
                }
            }
        }
    }

    if (showCardWrapper) {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = CardDark,
            border = BorderStroke(1.dp, BorderDark),
        ) {
            content()
        }
    } else {
        Column(modifier = modifier.fillMaxWidth()) {
            content()
        }
    }
}
