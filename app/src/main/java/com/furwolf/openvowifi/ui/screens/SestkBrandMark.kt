package com.furwolf.openvowifi.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import me.sestk.vowifi.R

@Composable
internal fun SestkBrandMark(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(percent = 26),
        color = colorResource(R.color.sestk_launcher_background)
    ) {
        Image(
            painter = painterResource(R.drawable.ic_sestk_launcher_foreground),
            contentDescription = null,
            // UI-024: Crop launcher safe-area padding and optically center the SIM + beacon silhouette.
            modifier = Modifier
                .fillMaxSize()
                .scale(1.36f)
                .offset(x = 0.5.dp, y = (-0.5).dp)
        )
    }
}
