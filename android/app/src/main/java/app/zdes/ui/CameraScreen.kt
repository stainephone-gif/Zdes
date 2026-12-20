package app.zdes.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.History
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import app.zdes.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.zdes.data.ImageUtils

@Composable
fun CameraScreen(vm: AppViewModel, onPhoto: (ByteArray, Boolean, Boolean) -> Unit, onNearby: () -> Unit, onCollection: () -> Unit) {
    var offlineDialog by remember { mutableStateOf(false) }
    val offline = vm.offline
    val needsCatalog = offline && vm.packTitle == null
    val firstPack = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importPack(uri)
    }
    if (offlineDialog) OfflineDialog(vm) { offlineDialog = false }
    var contribute by remember(offline) { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var busy by remember { mutableStateOf(false) }
    var serverSettings by remember { mutableStateOf(false) }
    if (serverSettings) ServerDialog { serverSettings = false }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                val photo = withContext(Dispatchers.IO) {
                    runCatching { ImageUtils.fromGallery(context, uri) }.getOrNull()
                }
                busy = false
                if (photo != null) onPhoto(photo, false, true)
                else vm.readError(true, "Не удалось прочитать файл. Выберите изображение до 16 МБ.")
            }
        }
    }

    var hasCamera by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { hasCamera = it }

    // Only a camera shot or an explicit tap on Nearby may request location. A denial
    // continues the same shot locally. No gallery selection goes through this callback.
    var pendingPhoto by remember { mutableStateOf<ByteArray?>(null) }
    var pendingNearby by remember { mutableStateOf(false) }
    val locationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        busy = false
        val frame = pendingPhoto
        pendingPhoto = null
        if (frame != null) onPhoto(frame, contribute, false)
        else if (pendingNearby) onNearby()
        pendingNearby = false
    }
    fun hasLocation() = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(context,
        Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun requestLocation() {
        vm.locationPrompted = true
        locationLauncher.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION))
    }
    fun selectPhoto() {
        if (needsCatalog) offlineDialog = true else gallery.launch("image/*")
    }

    LaunchedEffect(Unit) {
        if (!hasCamera) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    if (!hasCamera) {
        PermissionExplainer(vm::history, offline, { offlineDialog = true }, onCollection, { selectPhoto() }, { serverSettings = true }) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
        return
    }

    var flashOn by remember { mutableStateOf(false) }
    val imageCapture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
    }

    LaunchedEffect(flashOn) {
        imageCapture.flashMode =
            if (flashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val previewView = PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                }
                val providerFuture = ProcessCameraProvider.getInstance(ctx)
                providerFuture.addListener({
                    val provider = providerFuture.get()
                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture,
                    )
                }, ContextCompat.getMainExecutor(ctx))
                previewView
            },
        )

        Row(
            Modifier.align(Alignment.TopCenter).statusBarsPadding().fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.65f)).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = vm::history, enabled = !busy && !vm.installing) {
                Icon(Icons.Default.History, contentDescription = "История", tint = Color.White)
            }
            if (BuildConfig.DEBUG && !offline) {
                IconButton(onClick = { serverSettings = true }, enabled = !busy && !vm.installing) {
                    Icon(Icons.Default.Settings, contentDescription = "Сервер", tint = Color.White)
                }
            }
            TextButton(onClick = { offlineDialog = true }, enabled = !busy) {
                Text(if (vm.packTitle != null) "Каталог ✓" else "Каталог", color = Color.White)
            }
            if (offline && !needsCatalog) TextButton(onClick = { vm.localSearch(true) }, enabled = !busy && !vm.installing) {
                Text("Все доски", color = Color.White)
            } else if (!offline) TextButton(onClick = onCollection, enabled = !busy && !vm.installing) {
                Text("Находки", color = Color.White)
            }
            if (!offline) TextButton(
                enabled = !busy && !vm.installing,
                onClick = { if (contribute) contribute = false else confirm = true },
            ) {
                Text(if (contribute) "✓ Добавить" else "Добавить", color = Color.White)
            }
        }
        if (confirm) {
            AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text("Добавить новую доску?") },
                text = { Text("Если доски нет в базе, сервис попробует найти человека в открытых источниках. " +
                    "Имя, история и примерное место съёмки станут доступны другим. " +
                    "Нужна точная геопозиция. Разрешение действует для следующего снимка.") },
                confirmButton = {
                    TextButton(onClick = {
                        contribute = true
                        confirm = false
                    }) { Text("Разрешить") }
                },
                dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
            )
        }

        // Рамка-подсказка: помогает выровнять кадр по табличке (FR-2.2)
        Box(
            Modifier
                .align(Alignment.Center)
                .fillMaxWidth(0.86f)
                .aspectRatio(1.5f)
                .border(2.dp, Color.White.copy(alpha = 0.55f), RoundedCornerShape(6.dp)),
        )
        Text(
            if (needsCatalog) "Загрузите каталог для поиска" else "Наведите на табличку целиком",
            color = Color.White,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .align(Alignment.Center)
                .offset(y = 130.dp)
                .fillMaxWidth()
                .padding(horizontal = 32.dp),
        )

        Column(
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 110.dp)
                .background(Color.Black.copy(alpha = 0.75f), MaterialTheme.shapes.small)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (needsCatalog) {
                Button(onClick = { firstPack.launch(arrayOf("*/*")) }, enabled = !vm.installing) {
                    Text(if (vm.installing) "Проверяем…" else "Выбрать файл каталога")
                }
                vm.importMessage?.let { Text(it, color = Color.White, style = MaterialTheme.typography.labelMedium) }
            } else Text(
                when {
                    offline -> "Поиск на телефоне · " + vm.packTitle.orEmpty()
                    vm.packTitle != null -> "Если доска не найдена, снимок с геопозицией получат сервер и GigaChat"
                    else -> "Включён поиск на сервере и в GigaChat"
                },
                color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium,
            )
        }

        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding().padding(bottom = 24.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { selectPhoto() }, enabled = !busy && !vm.installing) {
                Icon(Icons.Default.PhotoLibrary, contentDescription = "Из галереи", tint = Color.White)
            }
            IconButton(onClick = { flashOn = !flashOn }, enabled = !busy) {
                Icon(
                    if (flashOn) Icons.Default.FlashOn else Icons.Default.FlashOff,
                    contentDescription = if (flashOn) "Выключить фонарик" else "Включить фонарик",
                    tint = Color.White,
                )
            }

            Box(
                Modifier
                    .size(74.dp)
                    .background(Color.White, CircleShape)
                    .clickable(enabled = !busy && !vm.installing) {
                        if (needsCatalog) {
                            offlineDialog = true
                            return@clickable
                        }
                        busy = true
                        imageCapture.takePicture(
                            ContextCompat.getMainExecutor(context),
                            object : ImageCapture.OnImageCapturedCallback() {
                                override fun onCaptureSuccess(image: ImageProxy) {
                                    val frame = try {
                                        val buffer = image.planes.first().buffer.duplicate()
                                        buffer.rewind()
                                        ByteArray(buffer.remaining()).also { buffer.get(it) } to image.imageInfo.rotationDegrees
                                    } catch (e: RuntimeException) {
                                        busy = false
                                        vm.readError(false, "Камера не передала кадр. Выберите снимок из галереи.")
                                        return
                                    } finally {
                                        image.close()
                                    }
                                    scope.launch {
                                        val prepared = withContext(Dispatchers.Default) {
                                            runCatching { ImageUtils.prepare(frame.first, frame.second) }.getOrNull()
                                        }
                                        if (prepared != null && !hasLocation() && !vm.locationPrompted) {
                                            pendingPhoto = prepared
                                            requestLocation()
                                            return@launch
                                        }
                                        busy = false
                                        if (prepared != null) onPhoto(prepared, contribute, false)
                                        else vm.readError(false, "Не удалось обработать кадр камеры. Выберите фото из галереи.")
                                    }
                                }

                                override fun onError(exception: ImageCaptureException) {
                                    busy = false
                                    vm.readError(false, "Ошибка камеры ${exception.imageCaptureError}. Откройте камеру заново или выберите фото из галереи.")
                                }
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
            }

            IconButton(onClick = {
                when {
                    needsCatalog -> offlineDialog = true
                    hasLocation() -> onNearby()
                    else -> {
                        pendingNearby = true
                        busy = true
                        requestLocation()
                    }
                }
            }, enabled = !busy && !vm.installing) {
                Icon(Icons.Default.Place, contentDescription = "Таблички рядом", tint = Color.White)
            }
        }
    }
}

@Composable
private fun PermissionExplainer(
    onHistory: () -> Unit,
    offline: Boolean, onOffline: () -> Unit,
    onCollection: () -> Unit, onGallery: () -> Unit, onSettings: () -> Unit, onRequest: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .systemBarsPadding().verticalScroll(rememberScrollState()).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Нужна камера", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(12.dp))
        Text(
            "Приложение узнаёт человека по фотографии таблички. Можно выбрать фото из галереи. " +
                (if (offline) "Снимок обрабатывается на телефоне."
                else "Снимок отправляется на сервер и в GigaChat для чтения надписи."),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onRequest) { Text("Разрешить") }
        TextButton(onClick = onGallery) { Text("Из галереи") }
        TextButton(onClick = onHistory) { Text("История") }
        TextButton(onClick = onOffline) { Text("Каталог") }
        if (!offline) TextButton(onClick = onCollection) { Text("Мои находки") }
        if (BuildConfig.DEBUG) TextButton(onClick = onSettings) { Text("Сервер") }
    }
}
