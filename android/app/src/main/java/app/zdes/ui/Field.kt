package app.zdes.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import kotlin.math.*

@Composable
fun Masthead(back: () -> Unit, camera: () -> Unit, history: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
        Box(Modifier.size(26.dp, 30.dp).background(Signal, RoundedCornerShape(6.dp, 6.dp, 13.dp, 13.dp)),
            contentAlignment = Alignment.Center) { Icon(Icons.Default.Place, null, Modifier.size(19.dp)) }
        Text("здесь", Modifier.padding(start = 6.dp).weight(1f), fontSize = 26.sp,
            fontWeight = FontWeight.Black, letterSpacing = (-1).sp, maxLines = 1)
        if (history != null) IconButton(onClick = history) { Icon(Icons.Default.History, "История") }
        IconButton(onClick = camera) { Icon(Icons.Default.PhotoCamera, "К камере") }
    }
    HorizontalDivider(color = Ink)
}

@Composable
fun Marker(label: String, active: Boolean = true) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (active) {
            Box(Modifier.size(9.dp).background(Signal, RoundedCornerShape(50)))
            Spacer(Modifier.width(8.dp))
        }
        Text(label.uppercase(), style = Tag)
    }
}

@Composable
fun Action(label: String, enabled: Boolean = true, click: () -> Unit) {
    Button(onClick = click, enabled = enabled, shape = RoundedCornerShape(35.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Signal, contentColor = Ink),
        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
        Text(label, fontWeight = FontWeight.Bold, fontSize = 16.sp)
    }
}

@Composable
fun Secondary(label: String, enabled: Boolean = true, click: () -> Unit) {
    OutlinedButton(onClick = click, enabled = enabled, shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Ink), modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
        Text(label, fontSize = 15.sp)
    }
}

@Composable
fun Contours(modifier: Modifier) {
    Canvas(modifier) {
        repeat(18) { i ->
            val path = Path()
            repeat(121) { j ->
                val angle = j * PI / 60
                val rad = (0.08 + i * .057) * (1 + .09 * sin(3 * angle + i * .16) + .14 * cos(5 * angle))
                val x = size.width * (.83 + cos(angle) * rad).toFloat()
                val y = size.height * (.26 + sin(angle) * rad).toFloat()
                if (j == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, Ink.copy(alpha = .12f), style = Stroke(.8.dp.toPx()))
        }
    }
}

@Composable
fun ScanPhoto(data: Any, crop: Boolean = false) {
    val context = LocalContext.current
    val request = remember(data) {
        ImageRequest.Builder(context).data(data)
            .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED).build()
    }
    AsyncImage(model = request, contentDescription = "Снимок доски", contentScale = if (crop) ContentScale.Crop else ContentScale.Fit,
        modifier = Modifier.fillMaxWidth().height(if (crop) 175.dp else 270.dp).background(Ink))
}

@Composable
fun Feature(title: String, address: String, lead: String?, photo: ByteArray?, open: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Cream)
        .clickable(onClickLabel = "Открыть граф связей", onClick = open)) {
        if (photo != null) ScanPhoto(photo, true)
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(title, style = if (title.length < 44) Display else Display.copy(fontSize = 28.sp, lineHeight = 30.sp),
                maxLines = 5, overflow = TextOverflow.Ellipsis)
            if (address.isNotBlank()) Text(address, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            lead?.takeIf { it.isNotBlank() }?.let {
                HorizontalDivider(color = Ink)
                Text(it, style = MaterialTheme.typography.bodyLarge, maxLines = 6, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.fillMaxWidth().background(Signal, RoundedCornerShape(35.dp))
                .heightIn(min = 52.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Hub, null, Modifier.size(21.dp))
                Text("Граф связей", Modifier.weight(1f).padding(horizontal = 10.dp), fontWeight = FontWeight.Bold)
                Icon(Icons.Default.NorthEast, null, Modifier.size(20.dp))
            }
        }
    }
}
