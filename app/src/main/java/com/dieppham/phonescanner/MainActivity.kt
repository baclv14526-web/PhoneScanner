package com.dieppham.phonescanner

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.RectF
import android.media.ExifInterface
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.dieppham.phonescanner.databinding.ActivityMainBinding
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var dao: CallRecordDao
    private lateinit var scanDao: ScanRecordDao   // nhật ký số đã quét (độc lập với lịch sử gọi)
    private var analyzer: PhoneNumberAnalyzer? = null
    private var pendingNumberToCall: String? = null
    private var camera: Camera? = null
    private var cameraProvider: ProcessCameraProvider? = null

    // Số hiện đang hiển thị trên card xác nhận (dạng chuẩn, không format)
    private var confirmedNumber: String = ""

    // true khi đang xử lý OCR cho ảnh chọn từ thư viện — chặn camera/nút khác can thiệp
    private var isProcessingGalleryImage = false

    // Tự động gọi ngay sau khi quét được số (không cần bấm xác nhận)
    private var autoCallEnabled = false
    private val PREFS_NAME = "phonescanner_prefs"
    private val PREF_AUTO_CALL = "auto_call_enabled"
    private val PREF_DEBUG = "debug_enabled"

    // --- Đèn flash / ánh sáng ---
    private lateinit var sensorManager: SensorManager
    private var lightSensor: Sensor? = null
    private var torchOn = false
    private var torchManualOverride = false   // true = người dùng tự bật/tắt thủ công
    private var lastLux = Float.MAX_VALUE

    companion object {
        // Ngưỡng lux: dưới đây thì coi là tối, bật torch tự động.
        // ~10 lux = phòng rất tối; ~50 lux = phòng đèn yếu; ~200 lux = đủ sáng trong nhà
        // Dùng 2 ngưỡng (hysteresis) để tránh nhấp nháy torch khi lux dao động sát ngưỡng.
        private const val LUX_DARK_THRESHOLD   = 50f   // tối hơn này → bật torch tự động
        private const val LUX_BRIGHT_THRESHOLD = 80f   // sáng hơn này → tắt torch tự động
    }

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else Toast.makeText(this, getString(R.string.permission_camera_denied), Toast.LENGTH_LONG).show()
        }

    private val requestCallPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) pendingNumberToCall?.let { doCall(it) }
            else Toast.makeText(this, getString(R.string.permission_call_denied), Toast.LENGTH_LONG).show()
        }

    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            uri?.let { scanImageFromGallery(it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Xem camera phủ kín màn hình kiểu FILL_CENTER (đặt tường minh vì analyzer quy đổi khung
        // xanh sang toạ độ ảnh dựa đúng trên giả định này).
        binding.previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        // Khung xanh là nguồn duy nhất về vị trí: mỗi lần bố cục đổi, cập nhật vùng OCR và các
        // thanh định vị (đèn pin, nút tự gọi, dòng gợi ý) theo khung.
        // post: đổi Guideline gọi requestLayout, không nên làm ngay giữa lúc đang bố cục.
        binding.scanOverlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            binding.scanOverlay.post { alignToScanFrame() }
        }

        dao = AppDatabase.get(this).callRecordDao()
        scanDao = AppDatabase.get(this).scanRecordDao()

        // Đọc cài đặt tự động gọi đã lưu
        autoCallEnabled = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(PREF_AUTO_CALL, false)

        setupDebugLabel()
        setupLightSensor()
        setupAutoCallButton()

        // Nút mở lịch sử (góc trên phải)
        binding.btnHistory.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }

        // Nút mở nhật ký số đã quét
        binding.btnScanLog.setOnClickListener {
            startActivity(Intent(this, ScanLogActivity::class.java))
        }

        // Nút torch thủ công
        binding.btnTorch.setOnClickListener { toggleTorchManual() }

        // Nút chọn ảnh từ thư viện để quét số
        binding.btnGallery.setOnClickListener {
            if (isProcessingGalleryImage) return@setOnClickListener
            pickImageLauncher.launch("image/*")
        }

        binding.btnCall.setOnClickListener {
            requestCallWithPermission(confirmedNumber)
        }

        binding.btnRescan.setOnClickListener {
            hideConfirmationCard()
            binding.scanOverlay.resetToScanning()
            analyzer?.resume()
            startCamera()   // bật lại camera khi quét lại
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) startCamera()
        else requestCameraPermission.launch(Manifest.permission.CAMERA)
    }

    // -------------------------------------------------------------------------
    // Công tắc DEBUG: hiện/ẩn khung thông tin OCR (nhớ trạng thái giữa các lần mở app)
    // -------------------------------------------------------------------------

    private fun setupDebugLabel() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val on = prefs.getBoolean(PREF_DEBUG, false)
        binding.switchDebug.label = "DEBUG"
        binding.switchDebug.contentDescription = "Hiện thông tin debug"
        binding.switchDebug.setChecked(on, animate = false)
        applyDebugVisible(on, animate = false)
        binding.switchDebug.onCheckedChange = { checked ->
            prefs.edit().putBoolean(PREF_DEBUG, checked).apply()
            applyDebugVisible(checked, animate = true)
        }
    }

    // analyzer.debugEnabled đọc từ tvDebug.visibility khi tạo analyzer (startCamera) và được cập nhật ở đây
    private fun applyDebugVisible(visible: Boolean, animate: Boolean) {
        analyzer?.debugEnabled = visible
        val v = binding.tvDebug
        v.animate().cancel()
        if (visible) {
            if (v.visibility != View.VISIBLE) {
                v.alpha = if (animate) 0f else 1f
                v.visibility = View.VISIBLE
                if (v.text.isNullOrEmpty()) v.text = "Đang chờ dữ liệu OCR…"
            }
            if (animate) v.animate().alpha(1f).setDuration(200).start()
        } else if (animate) {
            v.animate().alpha(0f).setDuration(200)
                .withEndAction { v.visibility = View.GONE }.start()
        } else {
            v.visibility = View.GONE
        }
    }

    // -------------------------------------------------------------------------
    // Nút bật/tắt tự động gọi
    // -------------------------------------------------------------------------

    private fun setupAutoCallButton() {
        // Khôi phục trạng thái đã lưu (không hoạt ảnh, không gọi callback)
        binding.btnAutoCall.setChecked(autoCallEnabled, animate = false)
        binding.btnAutoCall.onCheckedChange = { checked ->
            autoCallEnabled = checked
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(PREF_AUTO_CALL, autoCallEnabled)
                .apply()
            val msg = if (autoCallEnabled)
                "Tự động gọi: BẬT — quét số sẽ gọi ngay"
            else
                "Tự động gọi: TẮT"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Rung 2 nhịp ngắn kiểu "double tap" — dễ nhận biết hơn 1 nhịp đơn,
     * không gây khó chịu như rung dài.
     * Pattern: [delay, rung, nghỉ, rung] tính bằng ms
     */
    private fun vibrateDetected() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager)
                    .defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            val effect = VibrationEffect.createWaveform(
                longArrayOf(0, 60, 80, 60),
                intArrayOf(0, 180, 0, 255),
                -1
            )
            vibrator.vibrate(effect)
        } catch (_: Exception) {
            // Bỏ qua nếu thiết bị không hỗ trợ vibrator hoặc không có quyền
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1280, 720),    // đủ nét cho OCR, nhanh hơn Full HD
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                ).build()
            val imageAnalysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            // Đóng analyzer cũ để giải phóng TextRecognizer native (tránh leak mỗi lần Quét lại)
            analyzer?.close()
            val phoneAnalyzer = PhoneNumberAnalyzer(
                requiredStableFrames = 2,
                onStableNumberDetected = { numbers ->
                    runOnUiThread {
                        vibrateDetected()
                        binding.scanOverlay.flashSuccess()
                        showConfirmationCard(numbers)
                    }
                },
                onDebugInfo = { rawText, error ->
                    runOnUiThread { updateDebugLabel(rawText, error) }
                }
            )
            phoneAnalyzer.debugEnabled = binding.tvDebug.visibility == View.VISIBLE
            analyzer = phoneAnalyzer
            applyScanZone()   // analyzer mới phải biết khung xanh ngay từ frame đầu tiên
            imageAnalysis.setAnalyzer(cameraExecutor, phoneAnalyzer)

            try {
                cameraProvider.unbindAll()
                val boundCamera = cameraProvider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageAnalysis
                )
                this.cameraProvider = cameraProvider
                camera = boundCamera
                binding.scanOverlay.post { focusOnScanZone(boundCamera) }
                binding.previewView.setOnTouchListener { view, event ->
                    if (event.action == MotionEvent.ACTION_UP) {
                        val pt = binding.previewView.meteringPointFactory
                            .createPoint(event.x, event.y)
                        val action = FocusMeteringAction.Builder(
                            pt, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                        ).build()
                        camera?.cameraControl?.startFocusAndMetering(action)
                        view.performClick()
                    }
                    true
                }
            } catch (e: Exception) {
                Toast.makeText(this, "Không mở được camera: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // Giá trị Guideline lần trước — chỉ đặt lại khi đổi, tránh vòng lặp "bố cục → đặt Guideline →
    // bố cục lại" (setGuidelineBegin luôn gọi requestLayout).
    private var lastGuideTop = -1
    private var lastGuideBottom = -1

    /** Đưa Guideline trên/dưới về đúng mép khung xanh, rồi cập nhật vùng OCR. */
    private fun alignToScanFrame() {
        val frame = binding.scanOverlay.frameRect
        if (frame.isEmpty) return
        val top = frame.top.roundToInt()
        val bottom = frame.bottom.roundToInt()
        if (top != lastGuideTop) {
            lastGuideTop = top
            binding.guideFrameTop.setGuidelineBegin(top)
        }
        if (bottom != lastGuideBottom) {
            lastGuideBottom = bottom
            binding.guideFrameBottom.setGuidelineBegin(bottom)
        }
        applyScanZone()
    }

    /**
     * Báo cho analyzer vùng được phép nhận số = khung xanh (nới 8dp mỗi phía để số sát mép không
     * bị loại oan do sai số vài pixel). Toạ độ View; analyzer tự quy đổi sang toạ độ ảnh.
     */
    private fun applyScanZone() {
        val overlay = binding.scanOverlay
        val frame = overlay.frameRect
        if (frame.isEmpty || overlay.width <= 0 || overlay.height <= 0) return
        val tolerance = 8 * resources.displayMetrics.density
        val zone = RectF(frame).apply { inset(-tolerance, -tolerance) }
        analyzer?.setScanZone(overlay.width, overlay.height, zone)
    }

    private fun focusOnScanZone(camera: Camera) {
        val frame = binding.scanOverlay.frameRect
        if (frame.isEmpty) return
        val pt = binding.previewView.meteringPointFactory
            .createPoint(frame.centerX(), frame.centerY())
        val action = FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF)
            .disableAutoCancel().build()
        camera.cameraControl.startFocusAndMetering(action)
    }

    // -------------------------------------------------------------------------
    // Quét số điện thoại từ ảnh chọn trong thư viện
    // -------------------------------------------------------------------------

    // Bật lại camera sau khi quét ảnh thất bại — chỉ khi không có card xác nhận đang hiện
    // (nếu không, camera chạy ngầm dưới card và có thể ghi đè số đang hiển thị)
    // và đã có quyền camera.
    private fun resumeCameraIfIdle() {
        val hasPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (binding.cardConfirm.visibility != View.VISIBLE && camera == null && hasPermission) {
            startCamera()
        }
    }

    private fun scanImageFromGallery(uri: Uri) {
        if (isProcessingGalleryImage) return
        isProcessingGalleryImage = true

        // Tạm dừng camera để tránh xung đột: nếu camera đang quét trực tiếp và
        // cùng lúc OCR ảnh thư viện trả về, cả hai có thể cùng gọi showConfirmationCard()
        // và ghi đè lẫn nhau. Dừng hẳn camera trong lúc xử lý ảnh cho an toàn.
        analyzer?.pause()
        stopCamera()

        binding.layoutGalleryLoading.visibility = View.VISIBLE
        lifecycleScope.launch {
            var loadError: String? = null
            val bitmap = try {
                withContext(Dispatchers.IO) { loadRotatedBitmap(uri) }
            } catch (e: OutOfMemoryError) {
                loadError = "ảnh quá lớn so với bộ nhớ"
                null
            } catch (e: Exception) {
                loadError = e.message ?: e.javaClass.simpleName
                null
            }

            // Activity có thể đã bị destroy trong lúc decode ảnh (xoay màn hình, back...)
            if (isFinishing || isDestroyed) {
                bitmap?.recycle()
                return@launch
            }

            if (bitmap == null) {
                isProcessingGalleryImage = false
                binding.layoutGalleryLoading.visibility = View.GONE
                Toast.makeText(
                    this@MainActivity,
                    "Không đọc được ảnh đã chọn" + (loadError?.let { ": $it" } ?: ""),
                    Toast.LENGTH_LONG
                ).show()
                resumeCameraIfIdle()
                return@launch
            }

            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    if (isFinishing || isDestroyed) return@addOnSuccessListener
                    // Hàm riêng cho ảnh thư viện: chỉ lấy dòng/cụm số hợp lệ, bỏ qua mọi dòng khác,
                    // ghép được số bị ngắt dòng. Cộng thêm kết quả của hàm cũ làm dự phòng.
                    val numbers = (
                        PhoneNumberExtractor.extractForGallery(visionText) +
                            PhoneNumberExtractor
                                .extractCandidatesWithPosition(visionText, bitmap.height)
                                .map { it.number }
                        ).distinct()
                    if (numbers.isEmpty()) {
                        Toast.makeText(
                            this@MainActivity,
                            "Không tìm thấy số điện thoại hợp lệ trong ảnh",
                            Toast.LENGTH_LONG
                        ).show()
                        resumeCameraIfIdle()
                    } else {
                        vibrateDetected()
                        showConfirmationCard(numbers)
                    }
                }
                .addOnFailureListener { e ->
                    if (isFinishing || isDestroyed) return@addOnFailureListener
                    Toast.makeText(
                        this@MainActivity,
                        "Lỗi nhận diện: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                    resumeCameraIfIdle()
                }
                .addOnCompleteListener {
                    recognizer.close()
                    bitmap.recycle()
                    isProcessingGalleryImage = false
                    if (!isFinishing && !isDestroyed) {
                        binding.layoutGalleryLoading.visibility = View.GONE
                    }
                }
        }
    }

    /**
     * Đọc ảnh từ Uri và tự xoay lại theo thông tin EXIF (ảnh chụp từ một số
     * máy/app lưu sai chiều, cần đọc Orientation tag để xoay cho đúng trước khi OCR).
     * Đồng thời downsample nếu ảnh quá lớn để tránh OOM.
     */
    private fun loadRotatedBitmap(uri: Uri): Bitmap {
        val resolver = contentResolver

        // Bước 1: đọc kích thước gốc để tính tỉ lệ downsample (tránh OOM với ảnh to).
        // LƯU Ý QUAN TRỌNG: khi inJustDecodeBounds = true, decodeStream LUÔN trả về null
        // (chỉ điền outWidth/outHeight). Tuyệt đối không dùng giá trị trả về để kiểm tra
        // thành công — phải kiểm tra outWidth/outHeight.
        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = resolver.openInputStream(uri)
            ?: throw java.io.IOException("không mở được tệp ảnh")
        boundsStream.use { stream: InputStream ->
            BitmapFactory.decodeStream(stream, null, boundsOptions)
        }
        if (boundsOptions.outWidth <= 0 || boundsOptions.outHeight <= 0) {
            throw java.io.IOException(
                "định dạng ảnh không được hỗ trợ (${boundsOptions.outMimeType ?: "không rõ"})"
            )
        }

        var sampleSize = 1
        // 4096: ảnh chụp màn hình điện thoại (vd 1080x2400) giữ nguyên độ phân giải gốc.
        // Thu nhỏ còn một nửa làm chữ trong khung chat quá bé để OCR đọc.
        val maxDim = 4096
        while (boundsOptions.outWidth / sampleSize > maxDim ||
            boundsOptions.outHeight / sampleSize > maxDim
        ) {
            sampleSize *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val imageStream = resolver.openInputStream(uri)
            ?: throw java.io.IOException("không mở được tệp ảnh")
        val rawBitmap = imageStream.use { stream: InputStream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        } ?: throw java.io.IOException("không giải mã được ảnh")

        // Bước 2: đọc Exif orientation và xoay nếu cần.
        // Lỗi đọc Exif không được làm hỏng cả việc quét: coi như ảnh không cần xoay.
        val orientation = try {
            resolver.openInputStream(uri)?.use { stream: InputStream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val rotationDegrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90  -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }

        if (rotationDegrees == 0) return rawBitmap

        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(
            rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true
        )
        if (rotated !== rawBitmap) rawBitmap.recycle()
        return rotated
    }

    // Dựng nội dung debug thành các dòng gọn: mỗi dòng bị cắt "…" nếu dài nên không tràn khung.
    private fun updateDebugLabel(rawText: String, error: String?) {
        val sb = android.text.SpannableStringBuilder()
        fun line(text: String, color: Int, bold: Boolean = false) {
            if (sb.isNotEmpty()) sb.append('\n')
            val start = sb.length
            sb.append(text)
            sb.setSpan(android.text.style.ForegroundColorSpan(color), start, sb.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (bold) sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                start, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        fun clip(s: String, n: Int = 38) = if (s.length > n) s.take(n - 1) + "…" else s

        val gray = 0xFF9AA0A6.toInt(); val white = 0xFFE6E6EE.toInt()
        val green = 0xFF69F0AE.toInt(); val red = 0xFFFF8A80.toInt(); val yellow = 0xFFFFEB3B.toInt()

        when {
            error != null -> {
                line("⚠ LỖI", red, true)
                line(clip(error, 80), red)
            }
            rawText.isBlank() -> {
                line("📄 CHỮ ĐỌC ĐƯỢC", yellow, true)
                line("(chưa đọc được chữ)", gray)
            }
            else -> {
                val parts = rawText.split("\n---")
                val ocrLines = parts[0].lines().map { it.trim() }.filter { it.isNotEmpty() }
                val candLines = parts.getOrNull(1)?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

                line("📄 CHỮ ĐỌC ĐƯỢC", yellow, true)
                if (ocrLines.isEmpty()) line("(trống)", gray)
                ocrLines.take(4).forEach { line(clip(it), white) }
                if (ocrLines.size > 4) line("… +${ocrLines.size - 4} dòng", gray)

                if (candLines.isNotEmpty()) {
                    line("✅ SỐ TRONG KHUNG", green, true)
                    val re = Regex("""^(\S+)\s*\(y=([\d.,]+)\)$""")
                    candLines.take(3).forEach { c ->
                        val m = re.find(c)
                        if (m != null) line("${PhoneNumberExtractor.formatForDisplay(m.groupValues[1])}  y=${m.groupValues[2]}", green)
                        else line(clip(c), green)
                    }
                }
            }
        }
        binding.tvDebug.text = sb
    }

    private fun stopCamera() {
        cameraProvider?.unbindAll()
        camera = null
        // Tắt torch nếu đang bật
        if (torchOn) { torchOn = false; updateTorchButton() }
    }

    /**
     * Ghi nhật ký: mỗi số nhận diện được trong lượt quét này thành 1 bản ghi
     * (số, nhà mạng theo đầu số, thời điểm quét). Chạy nền; lỗi DB không được làm hỏng luồng quét.
     */
    private fun logScannedNumbers(numbers: List<String>) {
        val now = System.currentTimeMillis()
        val distinct = numbers.distinct()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // Cùng số quét lại trong vòng 1 phút sẽ được gộp thành "số lần quét" (xem logScan)
                distinct.forEach { scanDao.logScan(it, CarrierDetector.detect(it), now) }
            } catch (_: Exception) {
                // bỏ qua
            }
        }
    }

    // Hiện nhà mạng (theo đầu số) dưới số trên thẻ xác nhận
    private fun updateCarrierLabel(number: String) {
        val carrier = CarrierDetector.detect(number)
        binding.tvDetectedCarrier.text = carrier
        binding.tvDetectedCarrier.setTextColor(CarrierDetector.colorFor(carrier))
    }

    private fun showConfirmationCard(numbers: List<String>) {
        if (numbers.isEmpty()) return
        logScannedNumbers(numbers)   // ghi nhật ký cho cả camera và ảnh thư viện, kể cả khi tự động gọi
        stopCamera()   // tắt camera ngay khi đã có số

        // Chế độ tự động gọi: bỏ qua card xác nhận, gọi thẳng số đầu tiên
        if (autoCallEnabled) {
            requestCallWithPermission(numbers[0])
            // Reset overlay để sẵn sàng quét tiếp sau khi trở về app
            binding.scanOverlay.resetToScanning()
            return
        }

        // Hiện số đầu tiên (gần tâm khung nhất)
        confirmedNumber = numbers[0]
        binding.tvDetectedNumber.text = PhoneNumberExtractor.formatForDisplay(numbers[0])
        updateCarrierLabel(numbers[0])

        // Nếu có nhiều số trong khung: hiện nút chọn số khác
        if (numbers.size > 1) {
            binding.tvDetectedNumber.setOnClickListener {
                // Bấm vào số → hiện dialog chọn số khác trong khung
                val displayList = numbers.map { PhoneNumberExtractor.formatForDisplay(it) }
                    .toTypedArray()
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Chọn số điện thoại")
                    .setItems(displayList) { _, idx ->
                        confirmedNumber = numbers[idx]
                        binding.tvDetectedNumber.text = displayList[idx]
                        updateCarrierLabel(numbers[idx])
                    }
                    .show()
            }
            binding.tvDetectedNumber.paintFlags =
                binding.tvDetectedNumber.paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
        } else {
            binding.tvDetectedNumber.setOnClickListener(null)
            binding.tvDetectedNumber.paintFlags =
                binding.tvDetectedNumber.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG.inv()
        }

        binding.tvHint.visibility = View.GONE
        binding.cardConfirm.visibility = View.VISIBLE
        binding.cardConfirm.translationY = 80f * resources.displayMetrics.density
        binding.cardConfirm.alpha = 0f
        binding.cardConfirm.animate()
            .translationY(0f).alpha(1f)
            .setDuration(320).setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun hideConfirmationCard() {
        binding.cardConfirm.animate()
            .translationY(80f * resources.displayMetrics.density).alpha(0f)
            .setDuration(200).setInterpolator(DecelerateInterpolator())
            .withEndAction {
                binding.cardConfirm.visibility = View.GONE
                binding.tvHint.visibility = View.VISIBLE
            }.start()
    }

    private fun requestCallWithPermission(number: String) {
        if (number.isBlank()) return
        pendingNumberToCall = number
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE)
            == PackageManager.PERMISSION_GRANTED
        ) doCall(number)
        else requestCallPermission.launch(Manifest.permission.CALL_PHONE)
    }

    private fun doCall(number: String) {
        try {
            startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:$number")))
            lifecycleScope.launch {
                dao.insert(
                    CallRecord(
                        phoneNumber   = number,
                        displayNumber = PhoneNumberExtractor.formatForDisplay(number),
                        timestamp     = System.currentTimeMillis()
                    )
                )
            }
        } catch (e: SecurityException) {
            Toast.makeText(this, getString(R.string.permission_call_denied), Toast.LENGTH_LONG).show()
        }
    }

    // -------------------------------------------------------------------------
    // Đèn flash tự động theo độ sáng môi trường
    // -------------------------------------------------------------------------

    private val lightSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val lux = event.values[0]
            lastLux = lux
            if (torchManualOverride) return   // người dùng đang tự điều khiển, không can thiệp

            when {
                lux < LUX_DARK_THRESHOLD   && !torchOn -> setTorch(true,  auto = true)
                lux > LUX_BRIGHT_THRESHOLD && torchOn  -> setTorch(false, auto = true)
            }
        }
        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    private fun setupLightSensor() {
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        lightSensor   = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)

        if (lightSensor == null) {
            // Thiết bị không có cảm biến ánh sáng — chỉ dùng nút thủ công
            binding.btnTorch.visibility = View.VISIBLE
            updateTorchButton()
        }
        // Nếu có sensor, nút torch vẫn hiện nhưng nhỏ hơn (dùng để override)
        binding.btnTorch.visibility = View.VISIBLE
        updateTorchButton()
    }

    private fun setTorch(on: Boolean, auto: Boolean = false) {
        if (torchOn == on) return
        torchOn = on
        camera?.cameraControl?.enableTorch(on)
        if (!auto) {
            // Khi người dùng bấm thủ công: set override, tự tắt override sau 60s
            torchManualOverride = true
            binding.btnTorch.removeCallbacks(clearOverrideRunnable)
            binding.btnTorch.postDelayed(clearOverrideRunnable, 60_000)
        }
        updateTorchButton()
    }

    private val clearOverrideRunnable = Runnable {
        // Sau 60 giây tự trả quyền điều khiển về cho cảm biến ánh sáng
        torchManualOverride = false
    }

    private fun toggleTorchManual() {
        setTorch(!torchOn, auto = false)
    }

    private fun updateTorchButton() {
        binding.btnTorch.text = if (torchOn) "🔦" else "🔦"
        binding.btnTorch.alpha = if (torchOn) 1f else 0.45f
    }

    override fun onResume() {
        super.onResume()
        lightSensor?.let {
            sensorManager.registerListener(
                lightSensorListener, it,
                SensorManager.SENSOR_DELAY_NORMAL   // ~5 lần/giây, đủ dùng, không tốn pin
            )
        }
        // Khi quay lại app (sau khi gọi xong), bật lại camera nếu đang tắt và không có card
        resumeCameraIfIdle()
    }

    override fun onPause() {
        super.onPause()
        // Tắt torch và dừng cảm biến khi app ra nền
        sensorManager.unregisterListener(lightSensorListener)
        if (torchOn) setTorch(false, auto = true)
        torchManualOverride = false
    }

    override fun onDestroy() {
        super.onDestroy()
        binding.btnTorch.removeCallbacks(clearOverrideRunnable)
        analyzer?.close()
        cameraExecutor.shutdown()
    }

    init {
        cameraExecutor = Executors.newSingleThreadExecutor()
    }
}
