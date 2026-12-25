package com.salesfinder.app.ui

import androidx.compose.material.icons.automirrored.filled.ArrowBack
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FlashlightOff
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.salesfinder.app.scan.Barcodes
import com.salesfinder.app.scan.StableReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Point the camera at a product barcode; a valid, stable read opens the product. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun ScanScreen(onBack: () -> Unit, onBarcode: (String) -> Unit) {
    val context = LocalContext.current
    var hasCamera by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCamera = it }
    LaunchedEffect(Unit) { if (!hasCamera) permission.launch(Manifest.permission.CAMERA) }

    Column(Modifier.fillMaxSize().imePadding()) {  // the barcode field stays above the keyboard
        androidx.compose.material3.TopAppBar(
            title = { Text("סריקת ברקוד") },
            navigationIcon = {
                androidx.compose.material3.IconButton(onClick = onBack) {
                    androidx.compose.material3.Icon(Icons.AutoMirrored.Filled.ArrowBack, "חזרה")
                }
            },
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (hasCamera) {
                CameraScanner(onBarcode)
            } else {
                Column(
                    Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("כדי לסרוק ברקוד צריך גישה למצלמה", textAlign = TextAlign.Center)
                    Button(onClick = { permission.launch(Manifest.permission.CAMERA) }, Modifier.padding(top = 12.dp)) {
                        Text("אישור גישה למצלמה")
                    }
                }
            }
        }
        ManualEntry(onBarcode)
    }
}

@androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)     // proxy.image
@Composable
private fun CameraScanner(onBarcode: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptics = LocalHapticFeedback.current
    val currentOnBarcode by rememberUpdatedState(onBarcode)
    val previewView = remember { PreviewView(context) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var torchOn by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val executor = Executors.newSingleThreadExecutor()
        val scanner = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                // Retail formats only: fewer false reads, faster detection.
                .setBarcodeFormats(Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E, Barcode.FORMAT_ITF)
                .build()
        )
        val stable = StableReader(requiredReads = 2)
        val done = AtomicBoolean(false)
        val providerFuture = ProcessCameraProvider.getInstance(context)

        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(executor) { proxy ->
                val media = proxy.image
                if (media == null || done.get()) {
                    proxy.close()
                    return@setAnalyzer
                }
                scanner.process(InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees))
                    .addOnSuccessListener { codes -> // main thread
                        val value = codes.firstNotNullOfOrNull {
                            Barcodes.normalize(it.rawValue, isUpcE = it.format == Barcode.FORMAT_UPC_E)
                        }
                        if (value != null && stable.offer(value) && done.compareAndSet(false, true)) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            currentOnBarcode(value)
                        }
                    }
                    .addOnCompleteListener { proxy.close() }
            }
            provider.unbindAll()
            camera = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(context))

        onDispose {
            if (providerFuture.isDone) providerFuture.get().unbindAll()
            scanner.close()
            executor.shutdown()
            camera = null
        }
    }

    Box(Modifier.fillMaxSize()) {
        AndroidView({ previewView }, Modifier.fillMaxSize())
        // Aim frame, sized for a 1D retail barcode.
        Box(
            Modifier.align(Alignment.Center).fillMaxWidth(0.8f).height(140.dp)
                .border(3.dp, Color.White.copy(alpha = 0.9f), RoundedCornerShape(16.dp))
        )
        Surface(
            Modifier.align(Alignment.TopCenter).padding(16.dp),
            color = Color.Black.copy(alpha = 0.55f), contentColor = Color.White, shape = RoundedCornerShape(50),
        ) {
            Text("כוונו את הברקוד למסגרת", Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
        }
        if (camera?.cameraInfo?.hasFlashUnit() == true) {
            FilledTonalIconButton(
                onClick = { torchOn = !torchOn; camera?.cameraControl?.enableTorch(torchOn) },
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
            ) {
                Icon(if (torchOn) Icons.Filled.FlashlightOff else Icons.Filled.FlashlightOn, contentDescription = "פנס")
            }
        }
    }
}

/** For damaged barcodes, and for testing without a camera. */
@Composable
private fun ManualEntry(onBarcode: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    val valid = Barcodes.normalize(text) != null
    val submit = { Barcodes.normalize(text)?.let(onBarcode) }
    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = text,
            onValueChange = { v -> text = v.filter { it.isDigit() }.take(14) },
            label = { Text("או הקלידו ברקוד") },
            singleLine = true,
            isError = text.length >= 8 && !valid,
            supportingText = { if (text.length >= 8 && !valid) Text("ספרת ביקורת שגויה") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() }),
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = { submit() }, enabled = valid) {
            Icon(Icons.Filled.Search, contentDescription = "חיפוש", tint = if (valid) MaterialTheme.colorScheme.primary else Color.Gray)
        }
    }
}
