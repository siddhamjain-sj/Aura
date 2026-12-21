package dev.aura.assistant

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val BubbleCyan = Color(0xFF70E4FF)
private val BubbleViolet = Color(0xFFB7A4FF)
private val BubbleMint = Color(0xFF68EDBA)
private val BubbleDark = Color(0xFF05070B)

/**
 * One chat bubble (suggestion #3).
 * User = right side cyan→violet gradient. Assistant = left dark card
 * with source meta, an optional "Open in Settings" button, and
 * Copy / Share / Speak actions on every reply.
 */
@Composable
fun ChatBubbleView(
    message: ChatMessage,
    onOpenSettings: (String) -> Unit,
    onSpeak: (String) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    if (message.fromUser) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            Box(
                Modifier
                    .widthIn(max = 300.dp)
                    .background(
                        Brush.linearGradient(
                            listOf(BubbleCyan, BubbleViolet)
                        ),
                        RoundedCornerShape(18.dp)
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(
                    message.text,
                    color = BubbleDark,
                    fontSize = 15.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    } else {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Start
        ) {
            Box(
                Modifier
                    .widthIn(max = 330.dp)
                    .background(
                        Color(0xFF1A2333),
                        RoundedCornerShape(18.dp)
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        message.text,
                        color = Color.White,
                        fontSize = 15.sp,
                        lineHeight = 22.sp
                    )

                    if (message.meta.isNotBlank() &&
                        message.meta != "streaming"
                    ) {
                        Text(
                            message.meta,
                            color = BubbleMint,
                            fontSize = 11.sp
                        )
                    }

                    val openToken = message.openAction
                    if (openToken != null) {
                        Button(
                            onClick = { onOpenSettings(openToken) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                SettingsNavigator.buttonLabel(openToken)
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        TextButton(
                            onClick = {
                                clipboard.setText(
                                    AnnotatedString(message.text)
                                )
                                Toast.makeText(
                                    context,
                                    "Copy ho gaya ✓",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        ) {
                            Text("Copy", fontSize = 12.sp)
                        }

                        TextButton(
                            onClick = {
                                val share = Intent(
                                    Intent.ACTION_SEND
                                ).apply {
                                    type = "text/plain"
                                    putExtra(
                                        Intent.EXTRA_TEXT,
                                        message.text
                                    )
                                }
                                runCatching {
                                    context.startActivity(
                                        Intent.createChooser(
                                            share,
                                            "Share AURA jawab"
                                        )
                                    )
                                }
                            }
                        ) {
                            Text("Share", fontSize = 12.sp)
                        }

                        TextButton(
                            onClick = { onSpeak(message.text) }
                        ) {
                            Text("Speak", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}
