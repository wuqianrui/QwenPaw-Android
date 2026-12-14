package com.qwenpaw.chat.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.TouchDelegate
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.Toolbar
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.qwenpaw.chat.R
import com.qwenpaw.chat.data.ChatRepository
import com.qwenpaw.chat.model.ChatMessage
import com.qwenpaw.chat.model.HistoryMessage
import com.qwenpaw.chat.model.MessageSegment
import com.qwenpaw.chat.model.ApprovalOutcome
import com.qwenpaw.chat.model.PendingApproval
import com.qwenpaw.chat.model.TurnUsageResponse
import com.qwenpaw.chat.network.AgentService
import com.qwenpaw.chat.network.ApprovalService
import com.qwenpaw.chat.network.AuthService
import com.qwenpaw.chat.network.ModelService
import com.qwenpaw.chat.network.SSEEvent
import com.qwenpaw.chat.network.UploadService
import com.qwenpaw.chat.util.HapticAlert
import com.qwenpaw.chat.util.ImageDecode
import com.qwenpaw.chat.util.LocalMediaCache
import com.qwenpaw.chat.util.ModelIcons
import com.qwenpaw.chat.util.TokenManager
import com.qwenpaw.chat.widget.AIFaceBackdrop
import com.qwenpaw.chat.widget.AIFaceView
import com.qwenpaw.chat.widget.BotEmotion
import com.qwenpaw.chat.widget.Typewriter
import com.slientwhale.library.core.concurrent._delay
import com.slientwhale.library.core.kotlin.toast
import com.slientwhale.library.core.utils.TimeFormatUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 对话页面(从会话列表进入)
 *
 * - 通过 intent 参数携带 agentId / chatId / sessionId,历史记录直接经
 *   GET /api/chats/{chatId} 从服务端加载,不再读取本地数据库
 * - Toolbar 显示会话名,左侧返回会话列表,右侧环境徽标
 * - 历史中的 plugin_call 渲染为工具调用行;reasoning 渲染为思考行;
 *   plugin_call_output(工具执行结果)不展示
 */
class ChatActivity : AppCompatActivity() {

    private lateinit var repository: ChatRepository
    private lateinit var agentService: AgentService
    private lateinit var uploadService: UploadService
    // 模型列表服务:查询当前激活模型的 supports_image
    private var modelService: ModelService? = null
    private lateinit var adapter: ChatAdapter
    private lateinit var recyclerView: RecyclerView
    private lateinit var editTextMessage: AppCompatEditText
    private lateinit var buttonSend: ImageButton
    private lateinit var buttonAttach: ImageButton
    private lateinit var attachmentPreviewContainer: FrameLayout
    private lateinit var imageViewAttachmentPreview: ImageView
    private lateinit var buttonRemoveAttachment: ImageButton
    private lateinit var progressBar: ProgressBar
    private lateinit var toolbar: Toolbar
    private lateinit var imageViewToolbarModel: ImageView
    private lateinit var toolbarModelContainer: FrameLayout
    // 多媒体模型眼睛角标(支持图片输入时显示)
    private lateinit var imageViewEyeBadge: ImageView

    private lateinit var aiFaceView: AIFaceView

    private lateinit var tokenManager: TokenManager
    private lateinit var authService: AuthService

    private var chatJob: Job? = null

    // ---------------- 审批(审计) ----------------
    // 工具调用命中 ToolGuard 规则时服务端会建 PendingApproval 并阻塞 Agent(默认 300s)，
    // 客户端在这段窗口里轮询 push-messages，弹出审计面板让用户裁决(docs/qwenpaw/09 approval api.md)
    private var approvalService: ApprovalService? = null
    private var approvalWatcher: ApprovalWatcher? = null
    private var approvalDialog: Dialog? = null
    // 正在展示(或正在提交)的 request_id：轮询到同一条时不重复弹面板，提交失败后再放开重试
    private var approvalPendingId: String? = null

    // ---------------- 打字机外壳 ----------------
    // 服务端虽然逐字推流,但网络层会把事件攒成 100~500ms 一批到达(实测 109 次刷新集中在 1.1s 内,
    // 末尾还有一次近 200 字的大跳变),直接照原样渲染会看到"几段蹦出来"。
    // 这里把涨落解耦:网络给的是"目标全文",UI 按固定节奏往目标追,追到就停。
    private val typewriter by lazy {
        Typewriter(lifecycleScope) { text ->
            adapter.updateLastMessage(text)
            scrollToBottom()
        }
    }

    // ---------------- 等待期思考提示 ----------------
    // 首字要等模型推理,这段空窗期用打字机轮播提示语代替转圈。
    // 提示语渲染在气泡上方的辅助字里(不占气泡内容),切换处不停留,每句总时长比基准多 1.2 秒。
    private var thinkingJob: Job? = null
    // 注意:每句都以 emoji 开头(代理对),逐字推进必须按码点切分,见 startThinkingHint()
    private val thinkingPhrases = listOf(
        "🫧 思考，请耐心等待......",
        "🫧 好答案值得耐心思考......",
        "🖊️ 容我细细思考......"
    )

    // ---------------- 图片附件(Photo Picker → 上传 → 随消息发送) ----------------

    // 系统相册选图:设备不支持 Photo Picker 时自动回退到系统文件选择
    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> uri?.let { onImagePicked(it) } }

    // 待发送图片:本地缓存文件(气泡渲染用);上传完成前 pendingImageUrl 为 null
    private var pendingImageFile: File? = null
    // 上传返回的服务端路径(image_url,随对话请求发送)
    private var pendingImageUrl: String? = null
    private var imageUploading = false
    private var uploadJob: Job? = null

    // 编辑状态 决定是否显示发送按钮或者AI表情
    private var isEditState = MutableLiveData(false)
    // 决定表情的舞台背景
    private var isChatState = MutableLiveData(false)
    // AI emotion
    private var botState = MutableLiveData(BotEmotion.WAKING)


    // intent 参数:当前 agent 与会话
    private val agentId: String by lazy {
        intent.getStringExtra(EXTRA_AGENT_ID) ?: "default"
    }
    // 当前标题(可变):首次进入取 intent 传入的值,重命名后更新
    private var sessionName: String = ""
    private val initialSessionName: String by lazy {
        intent.getStringExtra(EXTRA_SESSION_NAME)?.takeIf { it.isNotBlank() } ?: "新对话"
    }

    // 会话条目 id(服务端 chat 的 UUID,用于 GET /api/chats/{chatId} 拉取历史)
    private val chatId: String? by lazy {
        intent.getStringExtra(EXTRA_CHAT_ID)?.takeIf { it.isNotBlank() }
    }

    // 会话 id:从列表进入时为服务端 session_id,新建对话时本地生成
    private val sessionId: String by lazy {
        intent.getStringExtra(EXTRA_SESSION_ID)?.takeIf { it.isNotBlank() } ?: generateSessionId()
    }

    // 新建对话(服务端尚无记录)时无需拉取历史
    private val isNewSession: Boolean by lazy {
        intent.getStringExtra(EXTRA_SESSION_ID).isNullOrBlank()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)

        tokenManager = TokenManager.getInstance(this)
        authService = AuthService()

        if (!tokenManager.hasCredentials()) {
            navigateToLogin()
            return
        }

        initViews()
        setupToolbar()
        refreshTokenAndEnter()
        setupAIFace()
    }

    private fun initViews() {
        toolbar = findViewById(R.id.toolbar)
        imageViewToolbarModel = findViewById(R.id.imageViewToolbarModel)
        toolbarModelContainer = findViewById(R.id.toolbarModelContainer)
        imageViewEyeBadge = findViewById(R.id.imageViewEyeBadge)
        aiFaceView = findViewById<AIFaceView>(R.id.ai_face)
        recyclerView = findViewById(R.id.recyclerViewMessages)
        editTextMessage = findViewById(R.id.editTextMessage)
        buttonSend = findViewById(R.id.buttonSend)
        buttonAttach = findViewById(R.id.buttonAttach)
        attachmentPreviewContainer = findViewById(R.id.attachmentPreviewContainer)
        imageViewAttachmentPreview = findViewById(R.id.imageViewAttachmentPreview)
        buttonRemoveAttachment = findViewById(R.id.buttonRemoveAttachment)
        progressBar = findViewById(R.id.progressBar)
        editTextMessage.addTextChangedListener(afterTextChanged = {
            text ->
            refreshEditState()
        })

        // 模型按钮的视觉直径只有 32dp,手指不容易点中。用 TouchDelegate 把命中区域
        // 向外扩 6dp(合计 44dp),视觉圆完全不变,只有可点范围变大。
        // 必须 post:布局完成前 getHitRect 拿到的是 0 尺寸。
        val touchSlop = (6 * resources.displayMetrics.density).toInt()
        toolbar.post {
            val hitRect = Rect()
            toolbarModelContainer.getHitRect(hitRect)
            hitRect.inset(-touchSlop, -touchSlop)
            toolbar.touchDelegate = TouchDelegate(hitRect, toolbarModelContainer)
        }
    }

    private fun setupToolbar() {
        sessionName = initialSessionName
        toolbar.title = sessionName
        toolbar.setNavigationOnClickListener { finish() }
        // 点击工具栏标题可编辑会话名(仅对已存在的会话生效)
        toolbar.setOnClickListener { onToolbarTitleClicked() }
    }

    /**
     * 设置 AI face 状态
     * */
    private fun setupAIFace(){
        isEditState.observeForever {
            state->
            aiFaceView.visibility = if (state)  View.GONE  else View.VISIBLE
            buttonSend.visibility = if (state)  View.VISIBLE  else View.GONE
        }
        isChatState.observeForever {
            state->
            // 如果是对话请求阶段就显示流光状态
            if(state){
                aiFaceView.setBackdropMode(AIFaceBackdrop.MODE_AURORA)
            }else{
                aiFaceView.setBackdropMode(AIFaceBackdrop.MODE_SOLID)
            }
        }
        botState.observeForever {
            aiFaceView.setState(it)
            // 如果是情绪化的表情，5秒之后置空为待命状态
            if(it == BotEmotion.HAPPY || it == BotEmotion.SAD){
                _delay(3000L){
                    botState.value = BotEmotion.LISTENING
                }
            }
        }
    }



    // ---------------- 会话标题修改(PUT /api/chats/{chatId}) ----------------

    /**
     * 点击工具栏标题:仅当存在 chatId(非新建会话)时弹出编辑对话框。
     * 保存时调用 PUT /api/chats/{chatId} 更新标题,成功后刷新标题并 setResult 通知列表页。
     */
    private fun onToolbarTitleClicked() {
        val targetChatId = chatId ?: run {
            Toast.makeText(this, "新建会话暂无标题可编辑", Toast.LENGTH_SHORT).show()
            return
        }
        showRenameSessionDialog(targetChatId)
    }

    private fun showRenameSessionDialog(targetChatId: String) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_edit_session_name, null)
        val editTextName = dialogView.findViewById<EditText>(R.id.editTextDialogSessionName)
        editTextName.setText(sessionName)
        editTextName.setSelection(editTextName.text.length)

        AlertDialog.Builder(this)
            .setTitle("编辑会话标题")
            .setView(dialogView)
            .setPositiveButton("保存") { _: DialogInterface, _: Int ->
                val newName = editTextName.text.toString().trim()
                if (newName.isEmpty() || newName == sessionName) return@setPositiveButton
                renameSession(targetChatId, newName)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renameSession(targetChatId: String, newName: String) {
        val token = tokenManager.getToken()
        val baseUrl = tokenManager.getBaseUrl()
        if (token.isNullOrEmpty() || baseUrl.isNullOrEmpty()) {
            showError("缺少登录信息,无法修改标题")
            return
        }
        val service = AgentService(baseUrl = baseUrl, authToken = token)

        Toast.makeText(this, "正在保存...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = service.renameChat(agentId, targetChatId, newName)
            result.onSuccess {
                sessionName = newName
                toolbar.title = newName
                Toast.makeText(this@ChatActivity, "标题已更新", Toast.LENGTH_SHORT).show()
                // 通知列表页刷新(同时带回新标题)
                val data = Intent().apply {
                    putExtra(EXTRA_RESULT_CHAT_ID, targetChatId)
                    putExtra(EXTRA_RESULT_NEW_NAME, newName)
                }
                setResult(Activity.RESULT_OK, data)
            }
            result.onFailure { e ->
                showError("修改标题失败: ${e.message}")
            }
        }
    }

    // ---------------- 登录态 & 数据加载 ----------------

    private fun refreshTokenAndEnter() {
        val baseUrl = tokenManager.getBaseUrl()
        val username = tokenManager.getUsername()
        val password = tokenManager.getPassword()
        val current = tokenManager.getCurrentAccount()

        if (baseUrl == null || username == null || password == null || current == null) {
            navigateToLogin()
            return
        }

        lifecycleScope.launch {
            val result = authService.login(baseUrl, username, password)
            result.onSuccess { response ->
                tokenManager.updateToken(current.id, response.token.orEmpty())
                initChat(baseUrl, response.token.orEmpty())
            }
            result.onFailure {
                Toast.makeText(this@ChatActivity, "Token刷新失败,请重新登录", Toast.LENGTH_SHORT).show()
                navigateToLogin()
            }
        }
    }

    /**
     * 读取当前 agent 的 active_model(GET /api/agents),按模型名匹配厂商标标显示在工具栏右侧;
     * 再经 GET /api/models 匹配 supports_image:
     * - 支持图片输入 → 显示附件按钮与工具栏右下角眼睛角标
     * - 接口失败或未匹配到时显示通用模型图标,不显示眼睛
     */
    private fun loadCurrentModelIcon() {
        lifecycleScope.launch {
            agentService.getAgents()
                .onSuccess { list ->
                    val active = list.firstOrNull { it.id == agentId }?.active_model
                    imageViewToolbarModel.setImageResource(
                        ModelIcons.of(active?.provider_id, active?.model)
                    )
                    // 匹配当前激活模型的 supports_image(供应商 id + 模型 id 双重匹配)
                    val supportsImage = modelService?.getModels()
                        ?.getOrNull()
                        ?.firstOrNull { it.id == active?.provider_id }
                        ?.extra_models.orEmpty()
                        .firstOrNull { it.id == active?.model }
                        ?.supports_image == true
                    refreshImageSupport(supportsImage)
                }
                .onFailure {
                    imageViewToolbarModel.setImageResource(ModelIcons.FALLBACK)
                    refreshImageSupport(false)
                }
        }
    }

    /** 当前激活模型是否支持图片输入:控制附件按钮显隐与工具栏眼睛角标 */
    private fun refreshImageSupport(supportsImage: Boolean) {
        imageViewEyeBadge.visibility = if (supportsImage) View.VISIBLE else View.GONE
        buttonAttach.visibility = if (supportsImage) View.VISIBLE else View.GONE
        // 当前模型不支持图片时清除已选附件
        if (!supportsImage && hasPendingImage()) {
            clearPendingImage()
        }
    }

    private fun initChat(baseUrl: String, token: String) {
        agentService = AgentService(baseUrl, token)
        uploadService = UploadService(baseUrl, token)
        modelService = ModelService(baseUrl, token)
        approvalService = ApprovalService(baseUrl, token)
        approvalWatcher = ApprovalWatcher(
            service = approvalService!!,
            sessionId = sessionId,
            scope = lifecycleScope,
            onPending = { pending -> onApprovalPending(pending) }
        )
        repository = ChatRepository(
            baseUrl = baseUrl,
            agentId = agentId,
            authToken = token,
            sessionId = sessionId
        )
        setupRecyclerView(this)
        setupClickListeners()
        loadCurrentModelIcon()
        loadMessages()
        // 进入会话先查一次：上一次退出时可能还挂着一条没裁决的审批(服务端内存态 300s 内有效)
        approvalWatcher?.checkOnce()
    }

    private fun setupRecyclerView(context: Context) {
        adapter = ChatAdapter(context = context, scope = lifecycleScope)
        // stackFromEnd:内容不足一屏时从底部开始排,流式增长时最后一条始终贴着底部,把上面的内容顶上去。
        // 否则列表从顶部排,长回答增长时会出现"回答气泡上方一大段空白、还能继续下滑"的错位。
        recyclerView.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        recyclerView.adapter = adapter
        // 彻底关掉 item 动画:流式时每秒约 40 次 notifyItemChanged,
        // 残留的淡入淡出/位移会让气泡之间出现空白,且要等更新停止才归位。
        // (只关 supportsChangeAnimations 不够——插入/移动类动画同样会残留)
        recyclerView.itemAnimator = null
    }

    /** 内容增长后把视图钉到最底部:等下一次布局完成再滚,避免用旧的 item 高度算位置而留白 */
    private fun scrollToBottom() {
        recyclerView.post {
            if (adapter.itemCount > 0) {
                recyclerView.scrollToPosition(adapter.itemCount - 1)
            }
        }
    }

    private fun setupClickListeners() {
        buttonSend.setOnClickListener {
            val message = editTextMessage.text.toString().trim()
            // 文本与图片至少有其一才可发送
            if (message.isNotEmpty() || hasPendingImage()) {
                sendMessage(message)
            }
        }
        // 点击模型图标切换当前 agent 的激活模型,成功后同步图标与眼睛角标/附件按钮。
        // 监听挂在容器上而不是 ImageView 上:容器是 TouchDelegate 的命中目标,
        // 这样圆外扩出来的那圈热区也能触发(见 initViews 里的 touchDelegate)
        toolbarModelContainer.setOnClickListener {
            ModelSwitchDialog.show(this, agentId) { providerId, model ->
                imageViewToolbarModel.setImageResource(
                    ModelIcons.of(providerId, model.name ?: model.id)
                )
                refreshImageSupport(model.supports_image == true)
            }
        }
        buttonAttach.setOnClickListener {
            if (imageUploading) {
                showError("图片上传中,请稍候")
                return@setOnClickListener
            }
            pickImageLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        buttonRemoveAttachment.setOnClickListener { clearPendingImage() }
    }

    // ---------------- 图片附件:选图 → 本地缓存 → 上传(docs/qwenpaw/08 upload.md) ----------------

    private fun hasPendingImage(): Boolean = pendingImageFile != null

    /** 文本非空或已选图片时进入编辑态(显示发送按钮) */
    private fun refreshEditState() {
        val hasText = !editTextMessage.text.isNullOrEmpty()
        isEditState.value = hasText || hasPendingImage()
    }

    /** 刷新输入栏上方的待发送图片缩略图 */
    private fun refreshAttachmentPreview() {
        // 缩略图圆角裁剪,与消息气泡图片样式一致
        imageViewAttachmentPreview.clipToOutline = true
        imageViewAttachmentPreview.background =
            androidx.core.content.ContextCompat.getDrawable(this, R.drawable.bg_image_bubble)
        val file = pendingImageFile
        if (file != null && file.exists()) {
            attachmentPreviewContainer.visibility = View.VISIBLE
            imageViewAttachmentPreview.setImageBitmap(ImageDecode.decodeSampled(file.absolutePath, 256))
        } else {
            attachmentPreviewContainer.visibility = View.GONE
            imageViewAttachmentPreview.setImageBitmap(null)
        }
    }

    /**
     * 选中图片:复制到本地缓存(pending- 临时名)并立即上传,
     * 成功后按服务端文件名(<hash>_<原名>)落盘,供历史消息回查渲染。
     */
    private fun onImagePicked(uri: Uri) {
        // 已有待发送图片时直接替换(取消在途上传并删除临时文件)
        clearPendingImage()
        lifecycleScope.launch(Dispatchers.IO) {
            val displayName = queryDisplayName(uri)
            val ext = displayName?.substringAfterLast('.', "")?.lowercase().orEmpty()
                .takeIf { it.length in 2..5 } ?: "png"
            val temp = File(LocalMediaCache.mediaDir(this@ChatActivity), "pending-${System.currentTimeMillis()}.$ext")
            val copied = runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                } != null && temp.length() > 0
            }.getOrDefault(false)

            withContext(Dispatchers.Main) {
                if (!copied) {
                    temp.delete()
                    showError("图片读取失败")
                    return@withContext
                }
                pendingImageFile = temp
                pendingImageUrl = null
                refreshAttachmentPreview()
                refreshEditState()
                uploadPendingImage(temp, displayName?.takeIf { it.isNotBlank() } ?: temp.name)
            }
        }
    }

    /** 上传待发送图片,成功后记录服务端路径(image_url)并把文件改名为服务端文件名 */
    private fun uploadPendingImage(file: File, fileName: String) {
        imageUploading = true
        uploadJob = lifecycleScope.launch {
            uploadService.upload(file, fileName)
                .onSuccess { response ->
                    imageUploading = false
                    val serverUrl = response.url
                    if (serverUrl.isNullOrBlank()) {
                        // 期间未被移除才提示失败
                        if (pendingImageFile == file) {
                            file.delete()
                            clearPendingImage()
                            showError("上传失败: 响应缺少 url")
                        }
                        return@onSuccess
                    }
                    // 以服务端文件名落盘,历史图片按同名回查本地缓存
                    val finalFile = File(LocalMediaCache.mediaDir(this@ChatActivity), LocalMediaCache.basenameOf(serverUrl))
                    if (file.exists() && file.absolutePath != finalFile.absolutePath) {
                        file.renameTo(finalFile)
                    }
                    if (pendingImageFile == file) {
                        pendingImageFile = finalFile.takeIf { it.exists() } ?: file
                        pendingImageUrl = serverUrl
                        refreshAttachmentPreview()
                        toast("图片已上传")
                    }
                }
                .onFailure { e ->
                    imageUploading = false
                    if (pendingImageFile == file) {
                        clearPendingImage()
                        showError("图片上传失败: ${e.message}")
                    }
                }
        }
    }

    /** 移除待发送图片:取消在途上传,删除未完成的临时文件;已落盘的 <hash>_<name> 缓存保留(历史渲染可回查) */
    private fun clearPendingImage() {
        uploadJob?.cancel()
        uploadJob = null
        imageUploading = false
        pendingImageFile?.takeIf { it.name.startsWith("pending-") }?.delete()
        pendingImageFile = null
        pendingImageUrl = null
        refreshAttachmentPreview()
        refreshEditState()
    }

    /** 读取相册文件的原始文件名(OpenableColumns.DISPLAY_NAME),失败返回 null */
    private fun queryDisplayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    } catch (e: Exception) {
        null
    }

    /** 进入会话时经 GET /api/chats/{chatId} 拉取服务端历史;新建对话直接跳过 */
    private fun loadMessages() {

        isChatState.value = true
        botState.value = BotEmotion.CONFUSED

        if (isNewSession) return
        val targetChatId = chatId ?: return
        lifecycleScope.launch {
            agentService.getChatHistory(agentId, targetChatId)
                .onSuccess { history ->
                    botState.value = BotEmotion.HAPPY
                    buildAggregatedMessages(history).forEach { adapter.addMessage(it) }
                    if (adapter.itemCount > 0) {
                        recyclerView.scrollToPosition(adapter.itemCount - 1)
                    }
                    isChatState.value = false
                }
                .onFailure { e ->
                    botState.value = BotEmotion.SAD
                    showError("历史加载失败: ${e.message}")
                    isChatState.value = false
                }
        }
    }

    /**
     * 把服务端历史聚合成 UI 消息:
     * - 连续的 assistant 消息(正文/思考/工具调用)合并为一条,时间与调用量取最后一条,时间只显示一次
     * - plugin_call 渲染为工具调用行(图标 + 参数),reasoning 渲染为思考行,
     *   plugin_call_output(工具执行结果)不展示
     */
    private fun buildAggregatedMessages(history: List<HistoryMessage>): List<ChatMessage> {
        val result = mutableListOf<ChatMessage>()
        val segments = mutableListOf<MessageSegment>()
        var timestamp = 0L
        var usage: String? = null

        fun flush() {
            if (segments.isEmpty()) return
            val plainText = segments.filterIsInstance<MessageSegment.Text>()
                .joinToString("\n\n") { it.text }
            result.add(
                ChatMessage(
                    role = "assistant",
                    content = plainText,
                    timestamp = timestamp,
                    usage = usage,
                    segments = segments.toList()
                )
            )
            segments.clear()
            usage = null
        }

        history.forEach { item ->
            when (item.role) {
                "user" -> {
                    flush()
                    val text = item.content
                        ?.filter { it.type == "text" }
                        ?.joinToString("\n") { it.text.orEmpty() }
                        .orEmpty()
                    // 历史图片:取 type=image 的 image_url(服务端绝对路径),
                    // 本地缓存命中(filesDir/media/<hash>_<原名>)则直接渲染,未命中显示占位图
                    val imageUrl = item.content
                        ?.firstOrNull { it.type == "image" && !it.image_url.isNullOrBlank() }
                        ?.image_url
                    if (text.isNotEmpty() || imageUrl != null) {
                        result.add(
                            ChatMessage(
                                role = "user",
                                content = text,
                                timestamp = TimeFormatUtils.formatUTC( item.metadata?.timestamp ,"yyyy-MM-dd'T'HH:mm:ss"),
                                imageServerPath = imageUrl,
                                imageLocalPath = imageUrl?.let { LocalMediaCache.resolve(this, it) }
                            )
                        )
                    }
                }
                "assistant" -> {
                    timestamp = TimeFormatUtils.formatUTC(item.metadata?.timestamp, "yyyy-MM-dd'T'HH:mm:ss")
                    item.metadata?.metadata?.qwenpaw_turn_usage
                        ?.let { formatTurnUsage(it) }
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { usage = it }
                    when (item.type) {
                        "message" -> {
                            val text = item.content
                                ?.filter { it.type == "text" }
                                ?.joinToString("\n") { it.text.orEmpty() }
                                .orEmpty()
                            if (text.isNotEmpty()) {
                                segments.add(MessageSegment.Text(text))
                            }
                        }
                        // 思考过程(type=reasoning):渲染为思考行,点击弹窗查看全文
                        "reasoning" -> {
                            val text = item.content
                                ?.filter { it.type == "text" }
                                ?.joinToString("\n") { it.text.orEmpty() }
                                .orEmpty()
                            if (text.isNotEmpty()) {
                                segments.add(MessageSegment.Reasoning(text))
                            }
                        }
                        "plugin_call" -> {
                            val data = item.content?.firstOrNull { it.type == "data" }?.data
                            if (data != null && !data.name.isNullOrBlank()) {
                                val params = parseToolParams(data.arguments)
                                if (params.isEmpty()) {
                                    val raw = data.arguments.orEmpty().trim()
                                    if (raw == "{}" || raw.isBlank()) {
                                        // 无参数工具(如 get_current_time):气泡仅显示工具名
                                        segments.add(
                                            MessageSegment.ToolCall(
                                                toolName = data.name,
                                                paramText = data.name,
                                                paramFull = "无参数"
                                            )
                                        )
                                    } else {
                                        // arguments 非 JSON 时兜底直接展示原文
                                        val flat = raw.replace('\n', ' ')
                                        segments.add(
                                            MessageSegment.ToolCall(
                                                toolName = data.name,
                                                paramText = truncate(flat, 50),
                                                paramFull = flat
                                            )
                                        )
                                    }
                                } else {
                                    val (firstKey, firstValue) = params.first()
                                    segments.add(
                                        MessageSegment.ToolCall(
                                            toolName = data.name,
                                            // 气泡内单行展示首个参数,换行替换为空格并截断到 50 字符
                                            paramText =
                                "$firstKey - ${truncate(firstValue.replace('\n', ' '), 50)}",
                                            // 弹窗展示全部参数(如 write_file 的 file_path 与 content),支持复制
                                            paramFull = params.joinToString("\n") { (k, v) -> "$k - $v" }
                                        )
                                    )
                                }
                            }
                        }
                        // plugin_call_output(工具执行结果)不展示
                    }
                }
            }
        }
        flush()
        return result
    }

    /** 解析 plugin_call 的 arguments(JSON 字符串),返回全部 参数名 到 参数值(保留原始换行) */
    private fun parseToolParams(arguments: String?): List<Pair<String, String>> {
        if (arguments.isNullOrBlank()) return emptyList()
        return try {
            val obj = JSONObject(arguments)
            obj.keys().asSequence().map { key ->
                key to obj.optString(key)
            }.toList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** 超过 max 长度时截断并以 ... 结尾 */
    private fun truncate(text: String, max:Int): String =
        if (text.length <= max) text else text.take(max) + "..."

    private fun sendMessage(message: String) {
        // 图片上传未完成时阻断发送
        if (imageUploading) {
            showError("图片上传中,请稍候")
            return
        }
        val imageUrl = pendingImageUrl
        val imageLocalPath = pendingImageFile?.absolutePath
        if (message.isEmpty() && imageUrl == null) return

        // 上一轮若还在推流,先停干净:取消协程 + 清空打字机游标 + 关掉思考提示语,
        // 否则新一轮的 Created 会复用上一轮残留的游标,气泡会从半截文本开始长
        chatJob?.cancel()
        resetReveal()
        stopThinkingHint()
        editTextMessage.text?.clear()
        // 附件已随本条消息消费,清除待发送状态(已落盘缓存保留)
        pendingImageFile = null
        pendingImageUrl = null
        refreshAttachmentPreview()
        refreshEditState()
        setLoading(true)

        isChatState.value = true
        botState.value = BotEmotion.SEARCHING

        adapter.addMessage(
            ChatMessage(
                role = "user",
                content = message,
                imageLocalPath = imageLocalPath,
                imageServerPath = imageUrl
            )
        )
        recyclerView.scrollToPosition(adapter.itemCount - 1)

        // 本轮开始即有工具被拦截的可能：先开轮询，别等用户看到回答才知道要审批
        approvalWatcher?.start()

        chatJob = lifecycleScope.launch {
            repository.sendMessage(message, imageUrl)
                .catch { e ->
                    showError("发送失败: ${e.message}")
                    setLoading(false)
                }
                .onCompletion {
                    // 流结束（正常/异常/取消）都要收尾：关 loading、停提示语、机器人回正
                    setLoading(false)
                    stopThinkingHint()
                    isChatState.value = false
                    botState.value = BotEmotion.HAPPY
                    // Agent 不再阻塞，pending 也就不会再变多
                    approvalWatcher?.stop()
                }
                // 事件 → UI 的映射关系：
                //   Created   → 先立一个空气泡，并在气泡上方开始轮播思考提示语
                //   Delta     → 逐字增量，交给 Typewriter 按 UI 节奏推进（不直接上屏）
                //   Completed → 用服务端全文立即落位，避免收尾还在慢慢追
                //   TurnUsage → 气泡下方小字显示 token 用量
                .collect { event ->
                    when (event) {
                        is SSEEvent.Created -> {
                            resetReveal()
                            adapter.addMessage(ChatMessage(role = "assistant", content = ""))
                            recyclerView.scrollToPosition(adapter.itemCount - 1)
                            // 首字到达前先在气泡里打字轮播思考提示,替代转圈
                            startThinkingHint()
                        }
                        is SSEEvent.Delta -> {
                            // token 级增量:event.text 是累积到目前的完整回答,交给打字机按 UI 节奏推进
                            // 流式排障开关:adb shell setprop log.tag.StreamTrace DEBUG
                            if (Log.isLoggable("StreamTrace", Log.DEBUG)) {
                                Log.d("StreamTrace", "delta ${System.currentTimeMillis()} len=${event.text.length}")
                            }
                            if (event.text.isNotEmpty() && adapter.itemCount > 0) {
                                stopThinkingHint()   // 真有字了,提示语让位
                                revealTo(event.text)
                            }
                        }
                        is SSEEvent.InProgress -> {
                            if (event.text.isNotEmpty() && adapter.itemCount > 0) {
                                stopThinkingHint()
                                revealTo(event.text)
                            }
                        }
                        is SSEEvent.Completed -> {
                            stopThinkingHint()
                            if (event.text.isNotEmpty()) {
                                // 最终文本以服务端为准,直接落位,避免收尾还在慢慢追
                                revealTo(event.text, immediate = true)
                            }
                        }
                        is SSEEvent.TurnUsage -> {
                            // 2.0 版本 turn_usage 调用量，显示在 Agent 气泡下方小字
                            val usageText = formatTurnUsage(event.usage)
                            if (usageText.isNotEmpty()) {
                                adapter.updateLastMessageUsage(usageText)
                            }
                        }
                        is SSEEvent.Error -> {
                            showError(event.message)
                            resetReveal()
                            stopThinkingHint()
                            adapter.updateLastMessage("错误: ${event.message}")
                        }
                        is SSEEvent.Unknown -> {
                            // 兜底:取回答段文本,跳过 reasoning(思考)段
                            val text = event.response.output
                                ?.firstOrNull { it.type != "reasoning" }
                                ?.content?.firstOrNull { it.type == "text" }?.text ?: ""
                            if (text.isNotEmpty()) {
                                revealTo(text, immediate = true)
                            }
                        }
                    }
                }
        }
    }

    /**
     * 把气泡推进到 [target] 全文。
     * - immediate=true:立刻到位(完成/错误/兜底场景)
     * - 否则交给 [Typewriter]:它只认"目标全文",按 24ms 一帧往目标追,网络成批到达也不影响观感。
     */
    private fun revealTo(target: String, immediate: Boolean = false) {
        if (adapter.itemCount == 0) return
        if (immediate) typewriter.finish(target) else typewriter.setTarget(target)
    }

    /** 新一轮消息开始:重置打字机状态 */
    private fun resetReveal() = typewriter.reset()

    /**
     * 在 Agent 气泡上方轮播思考提示语（无限循环，直到 [stopThinkingHint] 取消）：
     * 首字直接出现(不做打字动画,避免切换时有半拍空窗) → 第二个字起逐字吐出 → 打完立刻切下一句。
     * 每句总时长比基准速度多 1.2s(按字数平摊到每个字),切换处不留空档。
     */
    private fun startThinkingHint() {
        thinkingJob?.cancel()
        thinkingJob = lifecycleScope.launch {
            var index = 0
            while (isActive) {
                val phrase = thinkingPhrases[index % thinkingPhrases.size]
                // 按码点切分:提示语以 emoji 开头,按 UTF-16 下标切会把代理对劈成半个字符
                val total = phrase.codePointCount(0, phrase.length)
                if (total == 0) {
                    index++
                    continue
                }
                // 按 1.2s/句 的额外时长折算到每个字间隔
                val interval = THINKING_TYPE_INTERVAL_MS + THINKING_EXTRA_MS / total
                showHint(phrase.substring(0, phrase.offsetByCodePoints(0, 1)))   // 首字直接显示
                for (i in 2..total) {
                    delay(interval)
                    if (!isActive) return@launch
                    showHint(phrase.substring(0, phrase.offsetByCodePoints(0, i)))
                }
                index++
                // 切换处不停留:下一句的首字立刻覆盖当前句
            }
        }
    }

    private fun showHint(text: String) {
        if (adapter.itemCount == 0) return
        if (adapter.getLastMessage()?.role != "assistant") return
        // 提示语渲染在气泡上方的辅助字里,气泡本身先以空壳出现,首字到达后再填充
        adapter.updateLastMessageThinking(text)
        scrollToBottom()
    }

    /**
     * 停止提示语轮播并清空辅助字。
     * 首个增量到达、回答完成、发送失败、开始新一轮时都要调用,否则提示语会残留在气泡上方。
     */
    private fun stopThinkingHint() {
        thinkingJob?.cancel()
        thinkingJob = null
        // 清掉辅助字,避免残留
        if (adapter.itemCount > 0 && adapter.getLastMessage()?.role == "assistant") {
            adapter.updateLastMessageThinking(null)
        }
    }

    // ---------------- 审计(审批) ----------------

    /**
     * 轮询到本会话的待审批：弹出审计面板。
     * 同一 request_id 正在展示或正在提交时不重复弹，否则 2.5s 一次轮询会把面板反复顶掉。
     */
    private fun onApprovalPending(pending: PendingApproval) {
        val requestId = pending.request_id?.takeIf { it.isNotBlank() } ?: return
        // 页面正在退出时不再弹，避免窗口泄漏
        if (isFinishing || isDestroyed) return
        if (approvalPendingId == requestId) return

        approvalPendingId = requestId
        // 面板期间把气泡上方提示语换成「等待授权」，别一直转「思考中」
        setApprovalHint(pending.displayToolName)

        approvalDialog = ApprovalPanel.show(
            activity = this,
            pending = pending,
            onDecision = { allow -> submitApproval(pending, allow) },
            onDismiss = { timedOut ->
                approvalDialog = null
                // 超时：服务端已按 timed out 处理，记入已处理，避免下一轮轮询再弹一次
                if (timedOut) approvalWatcher?.markHandled(requestId)
                // 其它关闭（裁决/页面销毁）：放开这一条，若服务端仍视作 pending 下一轮会再弹
                if (approvalPendingId == requestId) approvalPendingId = null
            }
        )
        if (approvalDialog == null) {
            approvalPendingId = null
            resumeThinkingHint()
        } else {
            // 面板可能是用户切走、手机揣兜里的时候弹出来的，补一次震动，
            // 免得 300s 到期按超时处理、整条审批白白过期
            HapticAlert.approval(this)
        }
    }

    /**
     * 提交裁决。session_id 必须回填 pending 的 **root_session_id**（传 session_id 会 403），
     * 提交成功后把 request_id 记入已处理集合，后续轮询不再弹。
     */
    private fun submitApproval(pending: PendingApproval, allow: Boolean) {
        val requestId = pending.request_id?.takeIf { it.isNotBlank() } ?: return
        val service = approvalService ?: return
        // 提交期间锁住这一条，避免 2.5s 后的轮询把同一请求又弹出来
        approvalPendingId = requestId
        val rootSessionId = pending.root_session_id?.takeIf { it.isNotBlank() } ?: sessionId

        lifecycleScope.launch {
            val result = if (allow) {
                // scope 固定 exact：只放行本次字面目标，similar 等于给工具开白名单，不在 App 里提供
                service.approve(requestId, rootSessionId)
            } else {
                service.deny(requestId, rootSessionId, "用户在 App 中拒绝")
            }
            result.onSuccess { outcome ->
                approvalWatcher?.markHandled(requestId)
                approvalPendingId = null
                val tip = when (outcome) {
                    is ApprovalOutcome.Applied ->
                        if (allow) "已允许「${pending.displayToolName}」执行" else "已拒绝「${pending.displayToolName}」"
                    is ApprovalOutcome.AlreadyResolved -> "该审批已失效或已处理"
                }
                Toast.makeText(this@ChatActivity, tip, Toast.LENGTH_SHORT).show()
                resumeThinkingHint()
            }.onFailure { e ->
                // 提交失败不标记完成：放开这一条，下一轮轮询把面板再弹出来让用户重试
                approvalPendingId = null
                showError("审批提交失败: ${e.message}")
            }
        }
    }

    /** 面板展示期间：停掉「思考中」轮播，改显示等待授权（沿用气泡上方辅助字） */
    private fun setApprovalHint(toolName: String) {
        thinkingJob?.cancel()
        thinkingJob = null
        showHint("🛂 等待你授权「$toolName」执行...")
    }

    /** 裁决完成、Agent 继续运行：恢复思考提示语轮播 */
    private fun resumeThinkingHint() {
        if (chatJob?.isActive == true) startThinkingHint()
    }

    /** 格式化 turn_usage 调用量，例如: MiniMax-M3 · 输入 27752 / 输出 31 / 共 27783 tokens · 上下文 25.0% */
    private fun formatTurnUsage(response: TurnUsageResponse): String {
        val sb = StringBuilder()
        response.usage?.let { usage ->
            if (!usage.model_name.isNullOrEmpty()) {
                sb.append(usage.model_name).append(" · ")
            }
            sb.append("输入 ${usage.prompt_tokens ?: 0} / 输出 ${usage.completion_tokens ?: 0} / 共 ${usage.total_tokens ?: 0} tokens")
        }
        response.context_usage?.context_usage_ratio?.let { ratio ->
            sb.append(" · 上下文 ").append(String.format(Locale.getDefault(), "%.1f%%", ratio))
        }
        return sb.toString()
    }

    private fun setLoading(loading: Boolean) {
        // 等待期提示改由 Agent 气泡内的打字提示语承担,不再显示转圈
        progressBar.visibility = View.GONE
        buttonSend.isEnabled = !loading
    }

    private fun showError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun navigateToLogin() {
        val intent = Intent(this, LoginActivity::class.java)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        startActivity(intent)
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        chatJob?.cancel()
        // 停止审批轮询并关掉面板，否则协程会持有已销毁的 Activity
        approvalWatcher?.stop()
        approvalDialog?.dismiss()
        approvalDialog = null
        // 防泄漏：回调持有 Activity 引用
        aiFaceView.destroyView()
    }

    companion object {
        private const val EXTRA_AGENT_ID = "extra_agent_id"
        private const val EXTRA_CHAT_ID = "extra_chat_id"
        private const val EXTRA_SESSION_ID = "extra_session_id"
        private const val EXTRA_SESSION_NAME = "extra_session_name"

        // 思考提示语:每字基准间隔 / 每句额外增加的时长(平摊到每个字)
        private const val THINKING_TYPE_INTERVAL_MS = 105L
        private const val THINKING_EXTRA_MS = 1200L

        // setResult 回传:被修改标题的会话与新名称
        const val EXTRA_RESULT_CHAT_ID = "extra_result_chat_id"
        const val EXTRA_RESULT_NEW_NAME = "extra_result_new_name"

        /**
         * 进入对话页。
         *
         * @param chatId 会话条目 id(服务端 chat 的 UUID),用于 GET /api/chats/{chatId} 拉取历史;新建对话时传 null
         * @param sessionId 服务端会话 id;传 null 表示新建对话(由本地生成会话 id)
         */
        fun start(
            context: Context,
            agentId: String,
            chatId: String?,
            sessionId: String?,
            sessionName: String?
        ) {
            val intent = Intent(context, ChatActivity::class.java).apply {
                putExtra(EXTRA_AGENT_ID, agentId)
                putExtra(EXTRA_CHAT_ID, chatId)
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_SESSION_NAME, sessionName)
            }
            context.startActivity(intent)
        }

        /** 生成风格与服务端一致的会话 id: <时间戳>-<6位随机小写字母> */
        private fun generateSessionId(): String {
            val suffix = (1..6).map { ('a'..'z').random() }.joinToString("")
            return "${System.currentTimeMillis()}-$suffix"
        }
    }
}
