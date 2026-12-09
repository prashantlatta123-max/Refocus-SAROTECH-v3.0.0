package com.sarotech.refocus.ui.about

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sarotech.refocus.ui.components.DynamicApertureIcon
import com.sarotech.refocus.ui.theme.BurgundyAccent
import com.sarotech.refocus.ui.theme.GoldAccent
import com.sarotech.refocus.ui.theme.PureBlack

@Composable
fun AboutScreen(
    versionName: String = "3.0.0",
    onDismiss: (() -> Unit)? = null
) {
    val glassSurface = Color(0xFF141418).copy(alpha = 0.96f)
    val borderBrush = Brush.linearGradient(
        listOf(GoldAccent.copy(alpha = 0.50f), BurgundyAccent.copy(alpha = 0.65f))
    )

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(glassSurface)
            .border(0.9.dp, borderBrush, RoundedCornerShape(24.dp))
            .padding(horizontal = 24.dp, vertical = 28.dp)
    ) {
        DynamicApertureIcon(fStop = 0.95f, modifier = Modifier.size(54.dp))

        Spacer(Modifier.height(14.dp))

        Text(
            text = "Refocus",
            color = Color.White,
            fontSize = 25.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.2.sp
        )

        Text(
            text = "True 3D Depth DSLR Optics & AI Restore",
            color = Color(0xFF9A9AA2),
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp)
        )

        Spacer(Modifier.height(22.dp))

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF0A0A0D))
                .border(0.5.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(16.dp))
                .padding(vertical = 16.dp)
        ) {
            Text(
                text = "SAROTECH",
                color = GoldAccent,
                fontSize = 18.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 3.sp
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "By Prashant Latta",
                color = Color.White.copy(alpha = 0.92f),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }

        Spacer(Modifier.height(18.dp))

        Text(
            text = "Version $versionName  •  3D Depth AI  •  Zero Ads",
            color = Color(0xFF74747D),
            fontSize = 11.sp
        )

        if (onDismiss != null) {
            Spacer(Modifier.height(18.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(GoldAccent)
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = 26.dp, vertical = 8.dp)
            ) {
                Text(
                    text = "Close",
                    color = PureBlack,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}
