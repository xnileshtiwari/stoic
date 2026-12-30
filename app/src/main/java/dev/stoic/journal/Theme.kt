package dev.stoic.journal

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.*

internal val lightPalette=lightColorScheme(
    primary=Color(0xFFB83F1C),background=Color(0xFFFAF9F5),surface=Color(0xFFFAF9F5),
    onSurface=Color(0xFF262521),onBackground=Color(0xFF262521),surfaceContainer=Color(0xFFEEECE5),
    onSurfaceVariant=Color(0xFF706E66),outline=Color(0xFFCDCAC1),outlineVariant=Color(0xFFE3E1DA),
    secondary=Color(0xFFD7532C),tertiary=Color(0xFF908C82))
internal val nightPalette=darkColorScheme(
    primary=Color(0xFFFF9873),background=Color(0xFF191A19),surface=Color(0xFF191A19),
    onSurface=Color(0xFFF2EFE6),onBackground=Color(0xFFF2EFE6),surfaceContainer=Color(0xFF30312F),
    onSurfaceVariant=Color(0xFFB7B4A9),outline=Color(0xFF52534F),outlineVariant=Color(0xFF363733),
    secondary=Color(0xFFFF8156),tertiary=Color(0xFF9D9B94))
internal val paper @Composable get()=MaterialTheme.colorScheme.surface
internal val ink @Composable get()=MaterialTheme.colorScheme.onSurface
internal val grey @Composable get()=MaterialTheme.colorScheme.onSurfaceVariant
internal val line @Composable get()=MaterialTheme.colorScheme.outlineVariant
internal val outline @Composable get()=MaterialTheme.colorScheme.outline
internal val red @Composable get()=MaterialTheme.colorScheme.secondary
internal val rust @Composable get()=MaterialTheme.colorScheme.primary
internal val inset @Composable get()=MaterialTheme.colorScheme.surfaceContainer
internal val night @Composable get()=paper.luminance()<.5f

// Map white paper to the background and preserve the warm disc in the ink painting.
internal val nightInk=ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
    .80f,-1.43f,0f,0f,186f,
    -.39f,-.23f,0f,0f,184f,
    -.60f,-.02f,0f,0f,183f,
    0f,0f,0f,1f,0f
)))
