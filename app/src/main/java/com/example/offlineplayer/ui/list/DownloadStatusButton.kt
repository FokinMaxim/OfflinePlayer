package com.example.offlineplayer.ui.list

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.ui.theme.OfflinePlayerTheme

/** Зелёный «скачано»: единственный цвет, который не зависит от цветовой метки пользователя. */
private val DownloadedColor = Color(0xFF2E7D32)

/**
 * Кнопка-индикатор загрузки: она же показывает статус, она же им управляет.
 *
 * Отдельной надписи о статусе в строке нет намеренно — иначе одно и то же было бы написано
 * дважды. Значки текстовые, как и превью в строке: ради трёх символов тянуть набор иконок
 * в сборку незачем.
 *
 * Компонент:
 * - Вход: [status] записи и [percent] идущей загрузки (null — процентов пока нет).
 * - Выход: пиксели и [onClick] — ровно одно намерение, какое именно, решает вызывающий.
 * - Конфигурация: нет.
 * - Зависимости: нет.
 */
@Composable
fun DownloadStatusButton(
    status: DownloadStatus,
    percent: Int?,
    contentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    TextButton(
        onClick = onClick,
        // Скачанное уже никуда не денется: нажимать не на что.
        enabled = status != DownloadStatus.Completed,
        colors = ButtonDefaults.textButtonColors(
            contentColor = contentColor,
            disabledContentColor = DownloadedColor
        ),
        // Значки на кнопке — символы, и вслух они звучат набором знаков: для чтения с экрана
        // говорим то же самое словами.
        modifier = modifier.semantics { contentDescription = status.spokenLabel(percent) }
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (status == DownloadStatus.Downloading) {
                CircularProgressIndicator(
                    progress = { (percent ?: 0) / 100f },
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = contentColor
                )
            }
            Text(status.buttonLabel(percent))
        }
    }
}

/** Надпись на кнопке — это и статус, и обещание того, что произойдёт по нажатию. */
private fun DownloadStatus.buttonLabel(percent: Int?): String = when (this) {
    DownloadStatus.Downloading -> percent?.let { "⏸ $it%" } ?: "⏸ Пауза"
    DownloadStatus.Queued -> "▶ Скачать"
    DownloadStatus.Failed -> "⟳ Повторить"
    DownloadStatus.Completed -> "✓ Скачано"
}

/** То же самое словами — для чтения с экрана. */
private fun DownloadStatus.spokenLabel(percent: Int?): String = when (this) {
    DownloadStatus.Downloading -> percent?.let { "Пауза, скачано $it процентов" } ?: "Пауза"
    DownloadStatus.Queued -> "Скачать"
    DownloadStatus.Failed -> "Повторить загрузку"
    DownloadStatus.Completed -> "Скачано"
}

@Preview(showBackground = true)
@Composable
private fun DownloadStatusButtonPreview() {
    OfflinePlayerTheme {
        Row {
            DownloadStatusButton(DownloadStatus.Queued, null, Color.Black, {})
            DownloadStatusButton(DownloadStatus.Downloading, 42, Color.Black, {})
            DownloadStatusButton(DownloadStatus.Failed, null, Color.Black, {})
            DownloadStatusButton(DownloadStatus.Completed, null, Color.Black, {})
        }
    }
}
