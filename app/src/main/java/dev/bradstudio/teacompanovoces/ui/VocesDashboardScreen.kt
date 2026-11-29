package dev.bradstudio.teacompanovoces.ui

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.bradstudio.teacompanovoces.R
import dev.bradstudio.teacompanovoces.data.VoicePreferences
import dev.bradstudio.teacompanovoces.model.*
import dev.bradstudio.teacompanovoces.tts.NeuralTtsEngineManager

private object VocesColors {
    val BgCanvas = Color(0xFFEDF2F7)
    val CardWhite = Color(0xFFFFFFFF)
    val Grey100 = Color(0xFFF8FAFC)
    val Grey200 = Color(0xFFE2E8F0)
    val Grey300 = Color(0xFFCBD5E1)
    val Grey500 = Color(0xFF64748B)
    val Grey700 = Color(0xFF334155)
    val Grey900 = Color(0xFF1A2639)

    val Primary100 = Color(0xFFE2F1FC)
    val Primary200 = Color(0xFFB5DCF7)
    val Primary500 = Color(0xFF1875BD)
    val Primary700 = Color(0xFF0E4F85)
    val Primary900 = Color(0xFF072D4F)

    val Green100 = Color(0xFFDEF7E7)
    val Green300 = Color(0xFF8CD9AA)
    val Green500 = Color(0xFF238A4C)
    val Green900 = Color(0xFF104B28)

    val Amber100 = Color(0xFFFEF1D4)
    val Amber300 = Color(0xFFF2C263)
    val Amber900 = Color(0xFF5E3E05)

    val Girl100 = Color(0xFFFCE7F0)
    val GirlBorder = Color(0xFFF2B3CF)
    val GirlText = Color(0xFFA8245E)

    val Boy100 = Color(0xFFE0F4FC)
    val BoyBorder = Color(0xFF9EDAF2)
    val BoyText = Color(0xFF14729C)

    val DangerRed = Color(0xFFC52222)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VocesDashboardScreen(
    prefs: VoicePreferences,
    isEngineActive: Boolean,
    downloadedVoiceIds: Set<String>,
    availableUpdates: Map<String, Int>,
    downloadState: NeuralTtsEngineManager.VoiceDownloadState,
    isSpeakingPreview: Boolean,
    statusMessage: String?,
    onClearStatusMessage: () -> Unit,
    onChangeUiLanguage: (UiLanguage) -> Unit,
    onOpenAndroidTtsSettings: () -> Unit,
    onSelectDefaultSpanishVoice: (String) -> Unit,
    onDownloadVoice: (String) -> Unit,
    onUpdateVoice: (String) -> Unit,
    onDeleteVoice: (String) -> Unit,
    onPlaySample: (NeuralVoiceSpec) -> Unit,
    onSpeakLabText: (String, String, Float) -> Unit,
    onStopPreview: () -> Unit,
    onChangeBaseRate: (Float) -> Unit
) {
    val strings = remember(prefs.uiLanguage) { stringsFor(prefs.uiLanguage) }
    val config = LocalConfiguration.current
    val isWide = config.screenWidthDp >= 680 || config.orientation == Configuration.ORIENTATION_LANDSCAPE

    var activeTab by remember { mutableStateOf(VoiceLanguageGroup.SPANISH) }
    var showGuideModal by remember { mutableStateOf(false) }
    var pendingDeleteVoice by remember { mutableStateOf<NeuralVoiceSpec?>(null) }

    var labSelectedVoiceId by remember(prefs.defaultSpanishVoiceId) {
        mutableStateOf(prefs.defaultSpanishVoiceId)
    }
    var labText by remember {
        mutableStateOf(
            "Hola, soy tu voz infantil de TEAcompaño. Estoy lista para hablar en tu comunicador CAA."
        )
    }
    var sliderRate by remember(labSelectedVoiceId) {
        mutableFloatStateOf(
            VoiceCatalog.findById(labSelectedVoiceId)?.defaultPreviewRate ?: prefs.baseSpeechRate
        )
    }
    var labNotice by remember { mutableStateOf<String?>(null) }

    Scaffold(
        containerColor = VocesColors.BgCanvas,
        topBar = {
            HeaderBar(
                strings = strings,
                currentLanguage = prefs.uiLanguage,
                onChangeLanguage = onChangeUiLanguage
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (isWide) 24.dp else 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            if (!statusMessage.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = VocesColors.Primary100,
                    border = BorderStroke(1.5.dp, VocesColors.Primary200),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = statusMessage,
                            fontSize = 14.sp,
                            color = VocesColors.Primary900,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onClearStatusMessage) {
                            Text("OK", fontWeight = FontWeight.Bold, color = VocesColors.Primary700)
                        }
                    }
                }
            }

            // SECCIÓN 1: Estado del Motor TTS en Android
            EngineStatusBanner(
                strings = strings,
                isEngineActive = isEngineActive,
                onOpenSettings = onOpenAndroidTtsSettings,
                onOpenGuide = { showGuideModal = true }
            )

            // SECCIÓN 2: Catálogo de Voces Neuronales
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (isWide) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = strings.catalogTitle,
                                fontSize = 22.sp,
                                fontWeight = FontWeight.Bold,
                                color = VocesColors.Grey900
                            )
                            Text(
                                text = strings.catalogSubtitle,
                                fontSize = 14.sp,
                                color = VocesColors.Grey500
                            )
                        }
                        CatalogTabsRow(
                            strings = strings,
                            activeTab = activeTab,
                            onSelectTab = { activeTab = it }
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = strings.catalogTitle,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            color = VocesColors.Grey900
                        )
                        Text(
                            text = strings.catalogSubtitle,
                            fontSize = 14.sp,
                            color = VocesColors.Grey500
                        )
                        CatalogTabsRow(
                            strings = strings,
                            activeTab = activeTab,
                            onSelectTab = { activeTab = it }
                        )
                    }
                }

                if (downloadState.errorMessage != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xFFFDE8E8),
                        border = BorderStroke(1.dp, Color(0xFFF5B5B5)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Error: ${downloadState.errorMessage}",
                            fontSize = 13.sp,
                            color = VocesColors.DangerRed,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }

                val voicesInTab = VoiceCatalog.voicesForLanguage(activeTab)
                if (isWide) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        voicesInTab.forEach { spec ->
                            Box(modifier = Modifier.weight(1f)) {
                                VoiceCatalogCard(
                                    spec = spec,
                                    uiLanguage = prefs.uiLanguage,
                                    strings = strings,
                                    isDownloaded = spec.id in downloadedVoiceIds,
                                    hasUpdate = availableUpdates.containsKey(spec.id),
                                    isDefault = spec.id == prefs.defaultSpanishVoiceId,
                                    isDownloadingThis = downloadState.activeVoiceId == spec.id,
                                    anyDownloadActive = downloadState.activeVoiceId != null,
                                    downloadProgress = downloadState.progress,
                                    isSpeakingPreview = isSpeakingPreview,
                                    onSetDefault = { onSelectDefaultSpanishVoice(spec.id) },
                                    onDownload = { onDownloadVoice(spec.id) },
                                    onUpdate = { onUpdateVoice(spec.id) },
                                    onPlaySample = {
                                        if (isSpeakingPreview) onStopPreview() else onPlaySample(spec)
                                    },
                                    onRequestDelete = { pendingDeleteVoice = spec }
                                )
                            }
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        voicesInTab.forEach { spec ->
                            VoiceCatalogCard(
                                spec = spec,
                                uiLanguage = prefs.uiLanguage,
                                strings = strings,
                                isDownloaded = spec.id in downloadedVoiceIds,
                                hasUpdate = availableUpdates.containsKey(spec.id),
                                isDefault = spec.id == prefs.defaultSpanishVoiceId,
                                isDownloadingThis = downloadState.activeVoiceId == spec.id,
                                anyDownloadActive = downloadState.activeVoiceId != null,
                                downloadProgress = downloadState.progress,
                                isSpeakingPreview = isSpeakingPreview,
                                onSetDefault = { onSelectDefaultSpanishVoice(spec.id) },
                                onDownload = { onDownloadVoice(spec.id) },
                                onUpdate = { onUpdateVoice(spec.id) },
                                onPlaySample = {
                                    if (isSpeakingPreview) onStopPreview() else onPlaySample(spec)
                                },
                                onRequestDelete = { pendingDeleteVoice = spec }
                            )
                        }
                    }
                }
            }

            // SECCIÓN 3: Laboratorio / Probador CAA
            AacVoiceLabCard(
                strings = strings,
                labText = labText,
                onTextChange = {
                    labText = it
                    labNotice = null
                },
                selectedVoiceId = labSelectedVoiceId,
                onSelectVoice = {
                    labSelectedVoiceId = it
                    sliderRate = VoiceCatalog.findById(it)?.defaultPreviewRate ?: prefs.baseSpeechRate
                    labNotice = null
                },
                downloadedVoiceIds = downloadedVoiceIds,
                downloadState = downloadState,
                sliderRate = sliderRate,
                onRateChange = { sliderRate = it },
                onRateChangeFinished = { onChangeBaseRate(sliderRate) },
                isSpeakingPreview = isSpeakingPreview,
                labNotice = labNotice,
                onSpeakClick = {
                    if (labSelectedVoiceId in downloadedVoiceIds) {
                        labNotice = null
                        if (isSpeakingPreview) {
                            onStopPreview()
                        } else {
                            onSpeakLabText(labText, labSelectedVoiceId, sliderRate)
                        }
                    } else {
                        labNotice = strings.downloadNeededToTest
                    }
                },
                onDownloadSelectedClick = { onDownloadVoice(labSelectedVoiceId) }
            )

            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    if (showGuideModal) {
        ActivationGuideDialog(
            strings = strings,
            onDismiss = { showGuideModal = false },
            onGoToSettings = {
                showGuideModal = false
                onOpenAndroidTtsSettings()
            }
        )
    }

    pendingDeleteVoice?.let { voiceToDelete ->
        AlertDialog(
            onDismissRequest = { pendingDeleteVoice = null },
            title = { Text("${strings.deleteConfirmTitle}: ${voiceToDelete.displayName}") },
            text = { Text(strings.deleteConfirmDesc) },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteVoice(voiceToDelete.id)
                        pendingDeleteVoice = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = VocesColors.DangerRed)
                ) {
                    Text(strings.confirmDelete)
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { pendingDeleteVoice = null }) {
                    Text(strings.cancel)
                }
            }
        )
    }
}

@Composable
private fun HeaderBar(
    strings: UiStrings,
    currentLanguage: UiLanguage,
    onChangeLanguage: (UiLanguage) -> Unit
) {
    Surface(
        color = VocesColors.CardWhite,
        shadowElevation = 2.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_launcher_adaptive),
                    contentDescription = strings.appTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .border(1.5.dp, VocesColors.Primary200, RoundedCornerShape(12.dp))
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.appTitle,
                        fontSize = 18.sp,
                        lineHeight = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = VocesColors.Grey900,
                        maxLines = 2
                    )
                    Text(
                        text = strings.appSubtitle,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = VocesColors.Grey500,
                        maxLines = 2
                    )
                }
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(VocesColors.Grey200)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                UiLanguage.entries.forEach { lang ->
                    val selected = lang == currentLanguage
                    val label = if (lang == UiLanguage.SPANISH) "ES" else "EN"
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (selected) VocesColors.Primary500 else Color.Transparent)
                            .clickable { onChangeLanguage(lang) }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = label,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) Color.White else VocesColors.Grey700
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EngineStatusBanner(
    strings: UiStrings,
    isEngineActive: Boolean,
    onOpenSettings: () -> Unit,
    onOpenGuide: () -> Unit
) {
    val bgColor = if (isEngineActive) VocesColors.Green100 else VocesColors.Amber100
    val borderColor = if (isEngineActive) VocesColors.Green300 else VocesColors.Amber300
    val textColor = if (isEngineActive) VocesColors.Green900 else VocesColors.Amber900

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = bgColor,
        border = BorderStroke(2.dp, borderColor),
        shadowElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.White),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isEngineActive) "✓" else "!",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isEngineActive) VocesColors.Green500 else VocesColors.Amber900
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = if (isEngineActive) strings.engineActiveTitle else strings.engineInactiveTitle,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                    Text(
                        text = if (isEngineActive) strings.engineActiveDesc else strings.engineInactiveDesc,
                        fontSize = 14.sp,
                        color = textColor
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onOpenSettings,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = VocesColors.Primary500)
                ) {
                    Text(strings.openAndroidTtsSettings, fontWeight = FontWeight.Bold)
                }
                if (!isEngineActive) {
                    OutlinedButton(
                        onClick = onOpenGuide,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = Color.White,
                            contentColor = VocesColors.Grey900
                        ),
                        border = BorderStroke(1.5.dp, VocesColors.Grey300)
                    ) {
                        Text(strings.howToActivateButton, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun CatalogTabsRow(
    strings: UiStrings,
    activeTab: VoiceLanguageGroup,
    onSelectTab: (VoiceLanguageGroup) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = VocesColors.CardWhite,
        border = BorderStroke(1.5.dp, VocesColors.Grey300)
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            listOf(
                VoiceLanguageGroup.SPANISH to strings.spanishTab,
                VoiceLanguageGroup.ENGLISH to strings.englishTab
            ).forEach { (group, label) ->
                val selected = activeTab == group
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (selected) VocesColors.Primary100 else Color.Transparent)
                        .clickable { onSelectTab(group) }
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = label,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (selected) VocesColors.Primary900 else VocesColors.Grey700
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceCatalogCard(
    spec: NeuralVoiceSpec,
    uiLanguage: UiLanguage,
    strings: UiStrings,
    isDownloaded: Boolean,
    hasUpdate: Boolean,
    isDefault: Boolean,
    isDownloadingThis: Boolean,
    anyDownloadActive: Boolean,
    downloadProgress: Float,
    isSpeakingPreview: Boolean,
    onSetDefault: () -> Unit,
    onDownload: () -> Unit,
    onUpdate: () -> Unit,
    onPlaySample: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val cardBorderColor = if (isDefault && isDownloaded) VocesColors.Primary500 else VocesColors.Grey300
    val avatarBg = if (spec.gender == VoiceGender.GIRL) VocesColors.Girl100 else VocesColors.Boy100
    val avatarBorder = if (spec.gender == VoiceGender.GIRL) VocesColors.GirlBorder else VocesColors.BoyBorder
    val avatarText = if (spec.gender == VoiceGender.GIRL) VocesColors.GirlText else VocesColors.BoyText

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = VocesColors.CardWhite,
        border = BorderStroke(if (isDefault && isDownloaded) 2.5.dp else 1.5.dp, cardBorderColor),
        shadowElevation = if (isDefault && isDownloaded) 4.dp else 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(avatarBg)
                            .border(1.5.dp, avatarBorder, RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = spec.displayName.take(1),
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            color = avatarText
                        )
                    }
                    Column {
                        Text(
                            text = spec.displayName,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = VocesColors.Grey900
                        )
                        Text(
                            text = spec.localeLabel,
                            fontSize = 12.sp,
                            color = VocesColors.Grey500
                        )
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                val (pillBg, pillText, pillLabel) = when {
                    spec.isComingSoon -> Triple(VocesColors.Grey200, VocesColors.Grey700, strings.statusComingSoon)
                    isDownloadingThis -> Triple(
                        VocesColors.Primary100,
                        VocesColors.Primary900,
                        "${strings.statusDownloading} ${(downloadProgress * 100).toInt()}%"
                    )
                    hasUpdate && isDownloaded -> Triple(
                        VocesColors.Amber100,
                        VocesColors.Amber900,
                        "🔄 ${strings.updateAvailableBadge}"
                    )
                    isDownloaded -> Triple(VocesColors.Green100, VocesColors.Green900, "✓ ${strings.statusInstalled}")
                    else -> Triple(VocesColors.Primary100, VocesColors.Primary900, "${strings.statusAvailable} (${spec.sizeMbText})")
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = pillBg
                ) {
                    Text(
                        text = pillLabel,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = pillText,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            Text(
                text = if (uiLanguage == UiLanguage.ENGLISH) spec.roleEn else spec.roleEs,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = VocesColors.Grey700,
                modifier = Modifier.fillMaxWidth()
            )

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = VocesColors.Grey100,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (spec.isComingSoon) {
                        "${strings.architectureReadyBadge}  •  ${strings.offlineBadge}"
                    } else {
                        "${spec.sizeMbText}  •  ${strings.offlineBadge}  •  ${strings.streamingBadge}"
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = VocesColors.Grey700,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }

            if (isDownloadingThis) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${strings.statusDownloading} ${spec.displayName}...",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = VocesColors.Primary900
                        )
                        Text(
                            text = "${(downloadProgress * 100).toInt()}%",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = VocesColors.Primary900
                        )
                    }
                    LinearProgressIndicator(
                        progress = { downloadProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = VocesColors.Primary500,
                        trackColor = VocesColors.Grey200
                    )
                }
            }

            if (spec.isComingSoon) {
                OutlinedButton(
                    onClick = {},
                    enabled = false,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(strings.comingSoonAction)
                }
            } else if (!isDownloaded) {
                Button(
                    onClick = onDownload,
                    enabled = !anyDownloadActive,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = VocesColors.Primary500)
                ) {
                    Text(
                        text = if (isDownloadingThis) {
                            "${strings.statusDownloading}..."
                        } else {
                            "${strings.downloadVoiceButton} (${spec.sizeMbText})"
                        },
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isDefault) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = VocesColors.Primary100,
                            border = BorderStroke(1.5.dp, VocesColors.Primary500)
                        ) {
                            Text(
                                text = strings.defaultSpanishButton,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = VocesColors.Primary900,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = onSetDefault,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.5.dp, VocesColors.Primary500)
                        ) {
                            Text(
                                text = strings.setAsDefaultButton,
                                fontWeight = FontWeight.Bold,
                                color = VocesColors.Primary700
                            )
                        }
                    }

                    if (hasUpdate) {
                        Button(
                            onClick = onUpdate,
                            enabled = !anyDownloadActive,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = VocesColors.Primary500)
                        ) {
                            Text(
                                text = if (isDownloadingThis) {
                                    "${strings.statusDownloading}..."
                                } else {
                                    "🔄 ${strings.updateVoiceButton} (${spec.sizeMbText})"
                                },
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = onPlaySample,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = if (isSpeakingPreview) strings.stopSampleButton else strings.listenSampleButton,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    TextButton(onClick = onRequestDelete) {
                        Text(
                            text = strings.deleteVoiceButton,
                            color = VocesColors.DangerRed,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AacVoiceLabCard(
    strings: UiStrings,
    labText: String,
    onTextChange: (String) -> Unit,
    selectedVoiceId: String,
    onSelectVoice: (String) -> Unit,
    downloadedVoiceIds: Set<String>,
    downloadState: NeuralTtsEngineManager.VoiceDownloadState,
    sliderRate: Float,
    onRateChange: (Float) -> Unit,
    onRateChangeFinished: () -> Unit,
    isSpeakingPreview: Boolean,
    labNotice: String?,
    onSpeakClick: () -> Unit,
    onDownloadSelectedClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = VocesColors.CardWhite,
        border = BorderStroke(1.5.dp, VocesColors.Grey300),
        shadowElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Column {
                Text(
                    text = strings.labTitle,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = VocesColors.Grey900
                )
                Text(
                    text = strings.labSubtitle,
                    fontSize = 14.sp,
                    color = VocesColors.Grey500
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                strings.labQuickPhrases.forEach { phrase ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = VocesColors.Primary100,
                        border = BorderStroke(1.dp, VocesColors.Primary200),
                        modifier = Modifier.clickable { onTextChange(phrase) }
                    ) {
                        Text(
                            text = phrase,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = VocesColors.Primary900,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                        )
                    }
                }
            }

            OutlinedTextField(
                value = labText,
                onValueChange = onTextChange,
                placeholder = { Text(strings.labPlaceholder) },
                minLines = 2,
                maxLines = 4,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                VoiceCatalog.availableSpanishVoices().forEach { spec ->
                    val selected = spec.id == selectedVoiceId
                    val isReady = spec.id in downloadedVoiceIds
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) VocesColors.Primary100 else VocesColors.Grey100,
                        border = BorderStroke(
                            1.5.dp,
                            if (selected) VocesColors.Primary500 else VocesColors.Grey300
                        ),
                        modifier = Modifier.clickable { onSelectVoice(spec.id) }
                    ) {
                        Text(
                            text = if (isReady) "${spec.displayName} ✓" else spec.displayName,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) VocesColors.Primary900 else VocesColors.Grey700,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }
                }
            }

            Column {
                Text(
                    text = "${strings.rateLabel}: ${String.format("%.2f", sliderRate)}x",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = VocesColors.Grey700
                )
                Slider(
                    value = sliderRate,
                    onValueChange = onRateChange,
                    onValueChangeFinished = onRateChangeFinished,
                    valueRange = 0.60f..1.30f
                )
            }

            val isDownloadingSelected = downloadState.activeVoiceId == selectedVoiceId
            val anyDownloadActive = downloadState.activeVoiceId != null
            val selectedSpec = VoiceCatalog.findById(selectedVoiceId)

            if (isDownloadingSelected) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${strings.statusDownloading} ${selectedSpec?.displayName ?: ""}...",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = VocesColors.Primary900
                        )
                        Text(
                            text = "${(downloadState.progress * 100).toInt()}%",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = VocesColors.Primary900
                        )
                    }
                    LinearProgressIndicator(
                        progress = { downloadState.progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = VocesColors.Primary500,
                        trackColor = VocesColors.Grey200
                    )
                }
            } else if (labNotice != null && selectedVoiceId !in downloadedVoiceIds) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = labNotice,
                        fontSize = 13.sp,
                        color = VocesColors.Amber900,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = onDownloadSelectedClick,
                        enabled = !anyDownloadActive
                    ) {
                        Text(strings.downloadVoiceButton)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Button(
                    onClick = onSpeakClick,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isSpeakingPreview) VocesColors.DangerRed else VocesColors.Primary500
                    )
                ) {
                    Text(
                        text = if (isSpeakingPreview) strings.stopSampleButton else strings.speakNowButton,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun ActivationGuideDialog(
    strings: UiStrings,
    onDismiss: () -> Unit,
    onGoToSettings: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = VocesColors.CardWhite,
            shadowElevation = 10.dp,
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 540.dp)
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = strings.guideTitle,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = VocesColors.Grey900
                )
                Text(
                    text = strings.guideIntro,
                    fontSize = 14.sp,
                    color = VocesColors.Grey700
                )

                GuideStepBox(
                    stepNum = "1",
                    title = strings.guideStep1Title,
                    desc = strings.guideStep1Desc
                )

                GuideStepBox(
                    stepNum = "2",
                    title = strings.guideStep2Title,
                    desc = strings.guideStep2Desc
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)
                ) {
                    OutlinedButton(onClick = onDismiss, shape = RoundedCornerShape(12.dp)) {
                        Text(strings.guideClose)
                    }
                    Button(
                        onClick = onGoToSettings,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = VocesColors.Primary500)
                    ) {
                        Text(strings.guideGoToSettings, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideStepBox(stepNum: String, title: String, desc: String) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = VocesColors.Grey100,
        border = BorderStroke(1.5.dp, VocesColors.Grey300),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(VocesColors.Primary500),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stepNum,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = VocesColors.Grey900
                )
                Text(
                    text = desc,
                    fontSize = 13.sp,
                    color = VocesColors.Grey700
                )
            }
        }
    }
}
