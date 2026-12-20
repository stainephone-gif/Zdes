package app.zdes.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.zdes.data.*

@Composable
fun GraphPage(graph: Screen.Graph, vm: AppViewModel) {
    val focus = graph.focus
    val name = when (focus) {
        is Screen.LocalCard -> focus.plaque.heading()
        is Screen.Person -> focus.card.fullName
    }
    var selected by rememberSaveable { mutableIntStateOf(0) }
    val edges = graph.links
    val chosen = edges.getOrNull(selected)
    val group = selected / 4
    val visible = edges.drop(group * 4).take(4)
    val pages = (edges.size + 3) / 4
    val corners = listOf(Alignment.TopStart, Alignment.TopEnd, Alignment.BottomStart, Alignment.BottomEnd)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Marker("Граф связей") }
            if (pages > 1) {
                IconButton(onClick = { selected = (group - 1) * 4 }, enabled = group > 0) {
                    Icon(Icons.Default.ChevronLeft, "Предыдущие связи")
                }
                Text("${group + 1} / $pages", style = Tag)
                IconButton(onClick = { selected = (group + 1) * 4 }, enabled = group + 1 < pages) {
                    Icon(Icons.Default.ChevronRight, "Следующие связи")
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(name, style = Display.copy(fontSize = 29.sp, lineHeight = 31.sp),
            maxLines = 3, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(16.dp))
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        Box(Modifier.fillMaxWidth().height(310.dp * scale).clip(RoundedCornerShape(20.dp)).background(Cream)) {
            Contours(Modifier.matchParentSize())
            Canvas(Modifier.matchParentSize()) {
                visible.indices.forEach { i ->
                    val end = Offset(size.width * (if (i % 2 == 0) .25f else .75f),
                        size.height * (if (i < 2) .17f else .83f))
                    val active = i == selected % 4
                    drawLine(if (active) Signal else Ink, center, end, (if (active) 3.dp else 1.dp).toPx())
                }
            }
            visible.forEachIndexed { i, edge ->
                val active = i == selected % 4
                val shape = RoundedCornerShape(10.dp)
                Column(Modifier.align(corners[i]).fillMaxWidth(.5f).padding(7.dp).height(85.dp * scale)
                    .clip(shape).background(if (active) Ink else Color.White).border(1.dp, Ink, shape)
                    .clickable { selected = group * 4 + i }.padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    val fg = if (active) Color.White else Ink
                    Text(edge.kind.uppercase(), style = Tag, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(edge.title, fontWeight = FontWeight.Bold, fontSize = 14.sp, lineHeight = 16.sp,
                        maxLines = 3, color = fg, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis)
                }
            }
            Column(Modifier.align(Alignment.Center).fillMaxWidth(.58f).clip(RoundedCornerShape(32.dp))
                .background(Signal).clickable(onClickLabel = "Открыть карточку") { vm.detail(focus) }
                .padding(horizontal = 13.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("КАРТОЧКА", style = Tag)
                Text(name, fontWeight = FontWeight.Bold, fontSize = 15.sp, lineHeight = 17.sp, textAlign = TextAlign.Center,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.height(16.dp))
        if (chosen != null) {
            Marker(chosen.kind)
            Spacer(Modifier.height(6.dp))
            Text(chosen.title, style = MaterialTheme.typography.titleMedium)
            if (chosen.explanation != chosen.title) Text(chosen.explanation, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(14.dp))
            chosen.target?.let { p -> Action("Перейти к этой доске") { vm.graph(Screen.LocalCard(p)) } }
            chosen.person?.let { r -> Action("Перейти к человеку") { vm.openPerson(r.toId, r.plaqueId) } }
        } else Text("В этой карточке пока нет связей.")
        Spacer(Modifier.height(10.dp))
        Secondary(if (focus is Screen.LocalCard && focus.sample != null && focus.plaque.features.isEmpty())
            "Карточка и эталон" else "Открыть карточку") { vm.detail(focus) }
    }
}
