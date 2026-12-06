package com.example.settings

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.CheckCircleOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Tune
import com.example.keyboard.KeyboardSurface
import com.example.language.LanguageInputMethodKind
import com.example.layout.EnterActionType
import com.example.layout.KeyAction
import com.example.layout.KeyboardMode
import com.example.layout.ShiftState
import com.example.theme.CustomBackgroundConfig
import com.example.theme.CustomBackgroundPreset
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.BuildConfig
import com.example.R
import com.example.keyboard.KeyFeedbackType
import com.example.keyboard.KeyboardFeedbackManager
import com.example.layout.KeyboardHeightBounds
import com.example.theme.KeyboardThemePreset
import com.example.theme.KeyboardThemeRepository
import com.example.theme.RgbKeyboardConfig
import com.example.update.ApkInstallerHelper
import com.example.update.GitHubReleaseInfo
import com.example.update.UpdateNotificationHelper
import com.example.update.UpdateUiState
import com.example.voice.VoiceRecognitionMode
import kotlin.math.roundToInt

// Modern Light UI Palette (Blue & White Reference Design)
private val LightScreenBg = Color(0xFFF3F7FD)
private val LightCardWhite = Color(0xFFFFFFFF)
private val LightCardBorder = Color(0xFFE1EBF9)
private val PrimaryRoyalBlue = Color(0xFF1D63ED)
private val PrimaryBlueLight = Color(0xFF3E84F7)
private val PrimaryBlueSoftBg = Color(0xFFEAF2FF)
private val PrimaryBlueSoftBorder = Color(0xFFC7DCFF)
private val TextPrimaryNavy = Color(0xFF0F172A)
private val TextSecondarySlate = Color(0xFF52627A)
private val EnabledCheckGreen = Color(0xFF16A34A)
private val EnabledGreenSoftBg = Color(0xFFECFDF3)
private val EnabledGreenBorder = Color(0xFFABEFC6)
val UpdateBadgeRed = Color(0xFFDC2626)

private val BlueIconGradient =
  Brush.linearGradient(
    colors = listOf(Color(0xFF3E8BFF), Color(0xFF1A5CE6)),
  )

private val ModernLightSettingsColorScheme =
  lightColorScheme(
    primary = PrimaryRoyalBlue,
    onPrimary = Color.White,
    primaryContainer = PrimaryBlueSoftBg,
    onPrimaryContainer = PrimaryRoyalBlue,
    secondary = PrimaryBlueLight,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE2ECF9),
    onSecondaryContainer = TextPrimaryNavy,
    background = LightScreenBg,
    onBackground = TextPrimaryNavy,
    surface = LightCardWhite,
    onSurface = TextPrimaryNavy,
    surfaceVariant = Color(0xFFF1F5FB),
    onSurfaceVariant = TextSecondarySlate,
    outlineVariant = LightCardBorder,
  )

@Volatile var lastAppLogoUpdateBadgeVisible: Boolean = false
@Volatile var lastMeasuredAppLogoWidthPx: Int = 0
@Volatile var lastMeasuredAppLogoHeightPx: Int = 0
@Volatile var lastMeasuredUpdateBadgeWidthPx: Int = 0
@Volatile var lastMeasuredUpdateBadgeHeightPx: Int = 0

fun shouldShowAppLogoUpdateBadge(updateState: UpdateUiState): Boolean {
  return updateState is UpdateUiState.UpdateAvailable ||
    updateState is UpdateUiState.Downloading ||
    updateState is UpdateUiState.ReadyToInstall
}

enum class SettingsCategory {
  THEME_APPEARANCE,
  TYPING_FEEDBACK,
  VOICE_TYPING,
  APP_UPDATES,
  PERSONAL_LEARNING_DASHBOARD,
}

private enum class HeightDialogTarget {
  PORTRAIT,
  LANDSCAPE,
}

@Composable
fun SettingsHomeScreen(
  viewModel: SettingsViewModel,
  modifier: Modifier = Modifier,
  initialCategory: SettingsCategory? = null,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current

  val config by viewModel.userConfig.collectAsStateWithLifecycle()
  val personalLearningConsent by viewModel.personalLearningConsent.collectAsStateWithLifecycle()
  val imeStatus by viewModel.imeStatus.collectAsStateWithLifecycle()
  val updateState by viewModel.updateState.collectAsStateWithLifecycle()
  var notificationsEnabled by
    remember(context) { mutableStateOf(UpdateNotificationHelper.hasNotificationPermission(context)) }

  val preferencesRepo = remember(context) { KeyboardPreferencesRepository.getInstance(context) }
  val feedbackManager = remember(context) { KeyboardFeedbackManager(context, preferencesRepo) }
  DisposableEffect(feedbackManager) {
    onDispose { feedbackManager.release() }
  }

  var activeHeightDialog by remember { mutableStateOf<HeightDialogTarget?>(null) }
  var activeCategory by remember(initialCategory) { mutableStateOf(initialCategory) }
  var isCustomBgCustomizeOpen by remember { mutableStateOf(false) }
  var previewMode by remember { mutableStateOf(KeyboardMode.ALPHABET) }
  var previewShiftState by remember { mutableStateOf(ShiftState.LOWERCASE) }
  var previewTypedText by remember { mutableStateOf("") }
  var previewCursorPos by remember { androidx.compose.runtime.mutableIntStateOf(0) }
  var previewLangIndex by remember { androidx.compose.runtime.mutableIntStateOf(0) }
  val previewLanguages = remember {
    listOf(
      com.example.language.LanguageManager.EnglishLanguage,
      com.example.language.LanguageManager.BanglaProbhatLanguage,
      com.example.language.LanguageManager.BanglishLanguage,
      com.example.language.LanguageManager.HindiHinglishLanguage,
    )
  }

  val photoPickerLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
      if (uri != null) {
        viewModel.importCustomBackgroundImageAsync(context, uri)
      }
    }

  BackHandler(enabled = activeCategory != null) {
    activeCategory =
      if (activeCategory == SettingsCategory.PERSONAL_LEARNING_DASHBOARD) {
        SettingsCategory.TYPING_FEEDBACK
      } else {
        null
      }
  }

  DisposableEffect(lifecycleOwner, context) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        val currentPerm = UpdateNotificationHelper.hasNotificationPermission(context)
        notificationsEnabled = currentPerm
        if (currentPerm) {
          viewModel.onNotificationPermissionResult(true)
        }
        viewModel.refreshImeStatus(context)
        viewModel.refreshPersonalLearningConsent()
        viewModel.checkForUpdates(isAutomatic = true)
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    viewModel.refreshImeStatus(context)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  MaterialTheme(
    colorScheme = ModernLightSettingsColorScheme,
    typography = MaterialTheme.typography,
  ) {
    activeHeightDialog?.let { target ->
      val isPortrait = target == HeightDialogTarget.PORTRAIT
      val title =
        if (isPortrait) {
          stringResource(R.string.label_keyboard_height_portrait)
        } else {
          stringResource(R.string.label_keyboard_height_landscape)
        }
      val initialPercent =
        if (isPortrait) config.portraitHeightPercent else config.landscapeHeightPercent

      KeyboardHeightDialog(
        title = title,
        initialPercent = initialPercent,
        onDismissCancel = { activeHeightDialog = null },
        onConfirmOk = { newPercent ->
          if (isPortrait) {
            viewModel.setPortraitHeightPercent(newPercent)
          } else {
            viewModel.setLandscapeHeightPercent(newPercent)
          }
          activeHeightDialog = null
        },
      )
    }

    Scaffold(
      modifier = modifier.fillMaxSize(),
      contentWindowInsets = WindowInsets.safeDrawing,
      containerColor = LightScreenBg,
    ) { innerPadding ->
      Box(
        modifier =
          Modifier.fillMaxSize()
            .background(
              Brush.verticalGradient(
                colors = listOf(Color(0xFFEAF2FE), LightScreenBg, LightScreenBg),
              )
            )
            .padding(innerPadding),
        contentAlignment = Alignment.TopCenter,
      ) {
        val currentCategory = activeCategory
        Column(
          modifier =
            Modifier.widthIn(max = 600.dp)
              .fillMaxWidth()
              .verticalScroll(rememberScrollState())
              .padding(horizontal = 16.dp, vertical = 18.dp)
              .testTag(
                if (currentCategory == null) "settings_home_list"
                else "settings_category_detail_list"
              ),
          verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
          if (currentCategory == null) {
            // =========================================================================
            // MAIN SETTINGS DASHBOARD (Header + Active Status Card + 4 Category Cards)
            // =========================================================================
            // 1. Personal Keyboard Header + Settings & Preferences
            run {
              val showUpdateBadge = shouldShowAppLogoUpdateBadge(updateState)
              lastAppLogoUpdateBadgeVisible = showUpdateBadge
              if (!showUpdateBadge) {
                lastMeasuredUpdateBadgeWidthPx = 0
                lastMeasuredUpdateBadgeHeightPx = 0
              }
              Row(
                modifier = Modifier.fillMaxWidth().testTag("settings_header"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Row(
                  modifier = Modifier.weight(1f),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                  Box(
                    modifier = Modifier.testTag("settings_app_logo_container"),
                    contentAlignment = Alignment.Center,
                  ) {
                    Box(
                      modifier =
                        Modifier.size(46.dp)
                          .onSizeChanged {
                            lastMeasuredAppLogoWidthPx = it.width
                            lastMeasuredAppLogoHeightPx = it.height
                          }
                          .shadow(
                            elevation = 6.dp,
                            shape = RoundedCornerShape(13.dp),
                            spotColor = PrimaryRoyalBlue.copy(alpha = 0.28f),
                          )
                          .clip(RoundedCornerShape(13.dp))
                          .background(BlueIconGradient)
                          .testTag("settings_app_logo"),
                      contentAlignment = Alignment.Center,
                    ) {
                      Icon(
                        imageVector = Icons.Outlined.Keyboard,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(25.dp),
                      )
                    }
                    if (showUpdateBadge) {
                      Box(
                        modifier =
                          Modifier.align(Alignment.TopEnd)
                            .offset(x = 8.dp, y = (-6).dp)
                            .zIndex(1f)
                            .onSizeChanged {
                              lastMeasuredUpdateBadgeWidthPx = it.width
                              lastMeasuredUpdateBadgeHeightPx = it.height
                            }
                            .clip(RoundedCornerShape(6.dp))
                            .background(UpdateBadgeRed)
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                            .testTag("settings_app_logo_update_badge"),
                        contentAlignment = Alignment.Center,
                      ) {
                        Text(
                          text = "UPDATE",
                          color = Color.White,
                          fontSize = 8.sp,
                          lineHeight = 10.sp,
                          fontWeight = FontWeight.ExtraBold,
                          maxLines = 1,
                        )
                      }
                    }
                  }
                  Column {
                    Text(
                      text = stringResource(R.string.settings_title),
                      style = MaterialTheme.typography.titleLarge,
                      fontWeight = FontWeight.ExtraBold,
                      color = TextPrimaryNavy,
                    )
                    Text(
                      text = stringResource(R.string.settings_subtitle),
                      style = MaterialTheme.typography.bodySmall,
                      color = TextSecondarySlate,
                    )
                  }
                }

                IconButton(
                  onClick = { viewModel.refreshImeStatus(context) },
                  modifier = Modifier.size(36.dp).testTag("refresh_ime_status_button"),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = stringResource(R.string.btn_refresh_status),
                    tint = PrimaryRoyalBlue,
                    modifier = Modifier.size(20.dp),
                  )
                }
              }
            }

            // In-App Update Banner (Displayed when an update is available and notifications are disabled)
            if (updateState is UpdateUiState.UpdateAvailable && !notificationsEnabled) {
              val release = (updateState as UpdateUiState.UpdateAvailable).releaseInfo
              InAppUpdateBanner(
                release = release,
                onUpdateNow = {
                  activeCategory = SettingsCategory.APP_UPDATES
                  viewModel.startDownload(context, release)
                },
              )
            }

            // 2. Keyboard Active Status Card (Enable in Settings + Select Input Method)
            ImeActivationCard(
              imeStatus = imeStatus,
              onEnableClick = { viewModel.openSystemInputMethodSettings(context) },
              onSelectClick = { viewModel.showInputMethodPicker(context) },
            )

            // =========================================================================
            // EXACTLY FOUR SEPARATE SETTINGS CATEGORY CARDS ON MAIN DASHBOARD
            // =========================================================================

            // CATEGORY CARD 1: Keyboard Theme & Appearance
            SettingsDashboardCategoryCard(
              title = stringResource(R.string.section_keyboard_theme_appearance),
              subtitle = stringResource(R.string.subtitle_category_theme_appearance),
              icon = Icons.Outlined.Palette,
              tag = "category_card_theme_appearance",
              onClick = { activeCategory = SettingsCategory.THEME_APPEARANCE },
            )

            // CATEGORY CARD 2: Typing & Feedback
            SettingsDashboardCategoryCard(
              title = stringResource(R.string.section_typing),
              subtitle = stringResource(R.string.subtitle_category_typing_feedback),
              icon = Icons.Outlined.Keyboard,
              tag = "category_card_typing_feedback",
              onClick = { activeCategory = SettingsCategory.TYPING_FEEDBACK },
            )

            // CATEGORY CARD 3: Voice Typing (V2 Engine Controls)
            SettingsDashboardCategoryCard(
              title = "Voice Typing (V2 Engine Controls)",
              subtitle = stringResource(R.string.subtitle_category_voice_typing),
              icon = Icons.Outlined.Mic,
              tag = "category_card_voice_typing",
              onClick = { activeCategory = SettingsCategory.VOICE_TYPING },
            )

            // CATEGORY CARD 4: App Updates
            SettingsDashboardCategoryCard(
              title = stringResource(R.string.section_app_updates),
              subtitle = stringResource(R.string.subtitle_category_app_updates),
              icon = Icons.Outlined.SystemUpdate,
              tag = "category_card_app_updates",
              onClick = { activeCategory = SettingsCategory.APP_UPDATES },
            )

            Spacer(modifier = Modifier.height(16.dp))
          } else {
            // =========================================================================
            // DEDICATED CATEGORY DETAIL SCREEN
            // =========================================================================
            val (categoryTitle, categorySubtitle, categoryIcon) =
              when (currentCategory) {
                SettingsCategory.THEME_APPEARANCE ->
                  Triple(
                    stringResource(R.string.section_keyboard_theme_appearance),
                    stringResource(R.string.subtitle_category_theme_appearance),
                    Icons.Outlined.Palette,
                  )
                SettingsCategory.TYPING_FEEDBACK ->
                  Triple(
                    stringResource(R.string.section_typing),
                    stringResource(R.string.subtitle_category_typing_feedback),
                    Icons.Outlined.Keyboard,
                  )
                SettingsCategory.VOICE_TYPING ->
                  Triple(
                    "Voice Typing (V2 Engine Controls)",
                    stringResource(R.string.subtitle_category_voice_typing),
                    Icons.Outlined.Mic,
                  )
                SettingsCategory.APP_UPDATES ->
                  Triple(
                    stringResource(R.string.section_app_updates),
                    stringResource(R.string.subtitle_category_app_updates),
                    Icons.Outlined.SystemUpdate,
                  )
                SettingsCategory.PERSONAL_LEARNING_DASHBOARD ->
                  Triple(
                    stringResource(R.string.personal_learning_dashboard_title),
                    stringResource(R.string.personal_learning_dashboard_subtitle),
                    Icons.Outlined.Tune,
                  )
              }

            CategoryDetailHeader(
              title = categoryTitle,
              subtitle = categorySubtitle,
              icon = categoryIcon,
              onBackClick = {
                activeCategory =
                  if (currentCategory == SettingsCategory.PERSONAL_LEARNING_DASHBOARD) {
                    SettingsCategory.TYPING_FEEDBACK
                  } else {
                    null
                  }
              },
            )

            when (currentCategory) {
              SettingsCategory.THEME_APPEARANCE -> {
                // Dedicated Screen 1: Keyboard Theme & Appearance
                // Includes: Themes, Portrait & Landscape Keyboard Height, RGB Lighting, Individual Key Glow, RGB Brightness
                // (No Layout / Select Typing Language section)
                run {
                  SettingsDetailContainerCard(tag = "section_keyboard_theme") {
                    // 1A. Themes (Slate Dark, Crisp Light, OLED Pitch, Nord Frost)
                    Text(
                      text = "Themes",
                      style = MaterialTheme.typography.labelLarge,
                      fontWeight = FontWeight.Bold,
                      color = PrimaryRoyalBlue,
                      modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                    )
                    Text(
                      text = "Choose your preferred keyboard appearance style",
                      style = MaterialTheme.typography.bodySmall,
                      color = TextSecondarySlate,
                      modifier = Modifier.padding(bottom = 10.dp),
                    )

                    Row(
                      modifier = Modifier.fillMaxWidth(),
                      horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                      KeyboardThemePreset.entries.forEach { preset ->
                        val palette = KeyboardThemeRepository.paletteFor(preset)
                        val isSelected = config.themePreset == preset
                        val label =
                          if (preset == KeyboardThemePreset.OLED_BLACK) "OLED Pitch"
                          else preset.displayName

                        Column(
                          modifier =
                            Modifier.weight(1f)
                              .clip(RoundedCornerShape(10.dp))
                              .background(palette.keyboardBackground)
                              .border(
                                width = if (isSelected) 2.dp else 1.dp,
                                color =
                                  if (isSelected) {
                                    PrimaryRoyalBlue
                                  } else {
                                    palette.dividerColor
                                  },
                                shape = RoundedCornerShape(10.dp),
                              )
                              .clickable { viewModel.setThemePreset(preset) }
                              .padding(vertical = 12.dp, horizontal = 4.dp)
                              .testTag("theme_option_${preset.id}"),
                          horizontalAlignment = Alignment.CenterHorizontally,
                          verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                          Box(
                            modifier =
                              Modifier.size(20.dp)
                                .clip(CircleShape)
                                .background(palette.accentKeyBackground)
                          )
                          Text(
                            text = label,
                            color = palette.keyTextPrimary,
                            fontSize = 11.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                          )
                        }
                      }
                    }

                    SettingsRowDivider(modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))

                    // 1B. Keyboard Height (Portrait & Landscape)
                    Text(
                      text = "Keyboard Height",
                      style = MaterialTheme.typography.labelLarge,
                      fontWeight = FontWeight.Bold,
                      color = PrimaryRoyalBlue,
                      modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                    )

                    HeightPreferenceRow(
                      title = stringResource(R.string.label_keyboard_height_portrait),
                      percentValue = config.portraitHeightPercent,
                      onClick = { activeHeightDialog = HeightDialogTarget.PORTRAIT },
                      tag = "row_keyboard_height_portrait",
                    )

                    SettingsRowDivider(modifier = Modifier.padding(vertical = 4.dp))

                    HeightPreferenceRow(
                      title = stringResource(R.string.label_keyboard_height_landscape),
                      percentValue = config.landscapeHeightPercent,
                      onClick = { activeHeightDialog = HeightDialogTarget.LANDSCAPE },
                      tag = "row_keyboard_height_landscape",
                    )

                    SettingsRowDivider(modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))

                    // 1C. Integrated RGB Lighting, Individual Key Glow, RGB Brightness & Key-Press Effects
                    Column(
                      modifier =
                        Modifier.fillMaxWidth()
                          .testTag("section_rgb_gaming"),
                    ) {
                      Text(
                        text = stringResource(R.string.section_rgb_gaming),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = PrimaryRoyalBlue,
                        modifier = Modifier.padding(top = 2.dp, bottom = 2.dp),
                      )

                      // RGB Lighting
                      SettingsSwitchRow(
                        label = stringResource(R.string.label_rgb_enabled),
                        subtitle = stringResource(R.string.subtitle_rgb_enabled),
                        checked = config.rgbEnabled,
                        onCheckedChange = viewModel::setRgbEnabled,
                        tag = "switch_rgb_enabled",
                      )

                      SettingsRowDivider()

                      // Individual Key Glow
                      SettingsSwitchRow(
                        label = stringResource(R.string.label_rgb_key_glow),
                        subtitle = stringResource(R.string.subtitle_rgb_key_glow),
                        checked = config.rgbKeyGlowEnabled,
                        onCheckedChange = viewModel::setRgbKeyGlowEnabled,
                        tag = "switch_rgb_key_glow",
                      )

                      SettingsRowDivider()

                      // RGB Brightness (10% .. 100%)
                      Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Row(
                          modifier = Modifier.fillMaxWidth(),
                          horizontalArrangement = Arrangement.SpaceBetween,
                          verticalAlignment = Alignment.CenterVertically,
                        ) {
                          Text(
                            text =
                              stringResource(
                                R.string.label_rgb_brightness,
                                config.rgbBrightnessPercent,
                              ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = TextPrimaryNavy,
                          )
                          Text(
                            text = "${config.rgbBrightnessPercent}%",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = PrimaryRoyalBlue,
                          )
                        }
                        Slider(
                          value = config.rgbBrightnessPercent.toFloat(),
                          onValueChange = { viewModel.setRgbBrightnessPercent(it.roundToInt()) },
                          valueRange =
                            RgbKeyboardConfig.MIN_BRIGHTNESS_PERCENT.toFloat()..
                              RgbKeyboardConfig.MAX_BRIGHTNESS_PERCENT.toFloat(),
                          colors =
                            SliderDefaults.colors(
                              thumbColor = PrimaryRoyalBlue,
                              activeTrackColor = PrimaryRoyalBlue,
                              inactiveTrackColor = PrimaryBlueSoftBorder,
                            ),
                          modifier = Modifier.fillMaxWidth().testTag("slider_rgb_brightness"),
                        )
                      }

                      SettingsRowDivider()

                      // Enable/Disable Key-Press Effects
                      SettingsSwitchRow(
                        label = stringResource(R.string.label_key_press_effects_enabled),
                        subtitle = stringResource(R.string.subtitle_key_press_effects_enabled),
                        checked = config.keyPressEffectsEnabled,
                        onCheckedChange = viewModel::setKeyPressEffectsEnabled,
                        tag = "switch_key_press_effects",
                      )

                      SettingsRowDivider()

                      // Effect Style Selector (Color Wave, Neon Glow, Circuit Pulse, Particle Burst, Key Blaze)
                      Column(
                        modifier =
                          Modifier.fillMaxWidth()
                            .padding(vertical = 8.dp)
                            .testTag("key_press_effect_style_selector"),
                      ) {
                        Row(
                          modifier = Modifier.fillMaxWidth(),
                          horizontalArrangement = Arrangement.SpaceBetween,
                          verticalAlignment = Alignment.CenterVertically,
                        ) {
                          Text(
                            text = stringResource(R.string.label_key_press_effect_style),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = TextPrimaryNavy,
                          )
                          Text(
                            text = config.keyPressEffectStyle.displayName,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = PrimaryRoyalBlue,
                          )
                        }
                        Text(
                          text = config.keyPressEffectStyle.description,
                          style = MaterialTheme.typography.bodySmall,
                          color = TextSecondarySlate,
                          modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                        )

                        val styles = com.example.theme.KeyPressEffectStyle.entries
                        // Row 1: Color Wave, Neon Glow, Circuit Pulse
                        Row(
                          modifier = Modifier.fillMaxWidth(),
                          horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                          styles.take(3).forEach { stylePreset ->
                            val isSelected = config.keyPressEffectStyle == stylePreset
                            OutlinedButton(
                              onClick = { viewModel.setKeyPressEffectStyle(stylePreset) },
                              modifier =
                                Modifier.weight(1f)
                                  .testTag("key_press_effect_style_${stylePreset.id}"),
                              shape = RoundedCornerShape(10.dp),
                              border =
                                BorderStroke(
                                  width = if (isSelected) 1.5.dp else 1.dp,
                                  color = if (isSelected) PrimaryRoyalBlue else LightCardBorder,
                                ),
                              colors =
                                if (isSelected) {
                                  ButtonDefaults.outlinedButtonColors(
                                    containerColor = PrimaryBlueSoftBg,
                                    contentColor = PrimaryRoyalBlue,
                                  )
                                } else {
                                  ButtonDefaults.outlinedButtonColors(
                                    containerColor = Color(0xFFF8FAFE),
                                    contentColor = TextSecondarySlate,
                                  )
                                },
                              contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                            ) {
                              Text(
                                text = stylePreset.displayName,
                                fontSize = 11.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                              )
                            }
                          }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        // Row 2: Particle Burst, Key Blaze
                        Row(
                          modifier = Modifier.fillMaxWidth(),
                          horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                          styles.drop(3).forEach { stylePreset ->
                            val isSelected = config.keyPressEffectStyle == stylePreset
                            OutlinedButton(
                              onClick = { viewModel.setKeyPressEffectStyle(stylePreset) },
                              modifier =
                                Modifier.weight(1f)
                                  .testTag("key_press_effect_style_${stylePreset.id}"),
                              shape = RoundedCornerShape(10.dp),
                              border =
                                BorderStroke(
                                  width = if (isSelected) 1.5.dp else 1.dp,
                                  color = if (isSelected) PrimaryRoyalBlue else LightCardBorder,
                                ),
                              colors =
                                if (isSelected) {
                                  ButtonDefaults.outlinedButtonColors(
                                    containerColor = PrimaryBlueSoftBg,
                                    contentColor = PrimaryRoyalBlue,
                                  )
                                } else {
                                  ButtonDefaults.outlinedButtonColors(
                                    containerColor = Color(0xFFF8FAFE),
                                    contentColor = TextSecondarySlate,
                                  )
                                },
                              contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                            ) {
                              Text(
                                text = stylePreset.displayName,
                                fontSize = 11.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                              )
                            }
                          }
                        }
                      }

                      SettingsRowDivider()

                      // Animation Speed (10% .. 100%)
                      Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Row(
                          modifier = Modifier.fillMaxWidth(),
                          horizontalArrangement = Arrangement.SpaceBetween,
                          verticalAlignment = Alignment.CenterVertically,
                        ) {
                          Text(
                            text =
                              stringResource(
                                R.string.label_key_press_effect_speed,
                                config.keyPressEffectSpeedPercent,
                              ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = TextPrimaryNavy,
                          )
                          Text(
                            text = "${config.keyPressEffectSpeedPercent}%",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = PrimaryRoyalBlue,
                          )
                        }
                        Slider(
                          value = config.keyPressEffectSpeedPercent.toFloat(),
                          onValueChange = {
                            viewModel.setKeyPressEffectSpeedPercent(it.roundToInt())
                          },
                          valueRange =
                            com.example.theme.KeyPressEffectConfig.MIN_SPEED_PERCENT.toFloat()..
                              com.example.theme.KeyPressEffectConfig.MAX_SPEED_PERCENT.toFloat(),
                          colors =
                            SliderDefaults.colors(
                              thumbColor = PrimaryRoyalBlue,
                              activeTrackColor = PrimaryRoyalBlue,
                              inactiveTrackColor = PrimaryBlueSoftBorder,
                            ),
                          modifier =
                            Modifier.fillMaxWidth().testTag("slider_key_press_effect_speed"),
                        )
                      }

                      SettingsRowDivider()

                      // Effect Intensity (10% .. 100%)
                      Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Row(
                          modifier = Modifier.fillMaxWidth(),
                          horizontalArrangement = Arrangement.SpaceBetween,
                          verticalAlignment = Alignment.CenterVertically,
                        ) {
                          Text(
                            text =
                              stringResource(
                                R.string.label_key_press_effect_intensity,
                                config.keyPressEffectIntensityPercent,
                              ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = TextPrimaryNavy,
                          )
                          Text(
                            text = "${config.keyPressEffectIntensityPercent}%",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = PrimaryRoyalBlue,
                          )
                        }
                        Slider(
                          value = config.keyPressEffectIntensityPercent.toFloat(),
                          onValueChange = {
                            viewModel.setKeyPressEffectIntensityPercent(it.roundToInt())
                          },
                          valueRange =
                            com.example.theme.KeyPressEffectConfig.MIN_INTENSITY_PERCENT.toFloat()..
                              com.example.theme.KeyPressEffectConfig.MAX_INTENSITY_PERCENT.toFloat(),
                          colors =
                            SliderDefaults.colors(
                              thumbColor = PrimaryRoyalBlue,
                              activeTrackColor = PrimaryRoyalBlue,
                              inactiveTrackColor = PrimaryBlueSoftBorder,
                            ),
                          modifier =
                            Modifier.fillMaxWidth().testTag("slider_key_press_effect_intensity"),
                        )
                      }
                    }
                  }

                  Spacer(modifier = Modifier.height(14.dp))

                  // 1D. Custom Keyboard Background Card (Matching reference design)
                  SettingsDetailContainerCard(tag = "section_custom_background") {
                    Text(
                      text = stringResource(R.string.section_custom_background),
                      style = MaterialTheme.typography.labelLarge,
                      fontWeight = FontWeight.Bold,
                      color = PrimaryRoyalBlue,
                      modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                    )
                    Text(
                      text = stringResource(R.string.subtitle_custom_background),
                      style = MaterialTheme.typography.bodySmall,
                      color = TextSecondarySlate,
                      modifier = Modifier.padding(bottom = 10.dp),
                    )

                    // Enable/Disable Custom Background Switch
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_custom_bg_enabled),
                      subtitle = stringResource(R.string.subtitle_custom_bg_enabled),
                      checked = config.customBackgroundEnabled,
                      onCheckedChange = viewModel::setCustomBackgroundEnabled,
                      tag = "switch_custom_background_enabled",
                    )

                    SettingsRowDivider(modifier = Modifier.padding(vertical = 10.dp))

                    // Horizontal Preset & Photo Row
                    Text(
                      text = "Choose Background Image",
                      style = MaterialTheme.typography.bodyMedium,
                      fontWeight = FontWeight.SemiBold,
                      color = TextPrimaryNavy,
                      modifier = Modifier.padding(bottom = 8.dp),
                    )

                    Row(
                      modifier = Modifier.fillMaxWidth().testTag("row_custom_bg_presets"),
                      horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                      // 1. Add Photo Card (Gallery Photo Picker)
                      Column(
                        modifier =
                          Modifier.weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFFF0FDF4))
                            .border(
                              BorderStroke(1.2.dp, Color(0xFF86EFAC)),
                              shape = RoundedCornerShape(12.dp),
                            )
                            .clickable {
                              photoPickerLauncher.launch(
                                PickVisualMediaRequest(
                                  ActivityResultContracts.PickVisualMedia.ImageOnly
                                )
                              )
                            }
                            .padding(vertical = 14.dp, horizontal = 6.dp)
                            .testTag("card_add_photo"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                      ) {
                        Box(
                          modifier =
                            Modifier.size(36.dp)
                              .clip(CircleShape)
                              .background(Color(0xFF16A34A)),
                          contentAlignment = Alignment.Center,
                        ) {
                          Icon(
                            imageVector = Icons.Outlined.AddPhotoAlternate,
                            contentDescription = "Add Photo",
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                          )
                        }
                        Text(
                          text = stringResource(R.string.label_add_photo),
                          color = Color(0xFF15803D),
                          fontSize = 11.sp,
                          fontWeight = FontWeight.Bold,
                          textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                          maxLines = 2,
                        )
                      }

                      // 2. Custom Photo Card (if image imported)
                      if (config.customBackgroundImagePath != null) {
                        val isCustomSelected =
                          config.customBackgroundEnabled &&
                            config.customBackgroundPresetId == CustomBackgroundPreset.CUSTOM.id
                        val previewConfigForSettingsCard =
                          remember(
                            config.customBackgroundImagePath,
                            config.customBackgroundImageLastModified,
                            config.customBackgroundBlurPercent,
                            config.customBackgroundBrightnessPercent,
                            config.customBackgroundHorizontalCropOffsetPercent,
                            config.customBackgroundVerticalCropOffsetPercent,
                          ) {
                            config.customBackgroundConfig.copy(
                              enabled = true,
                              presetId = CustomBackgroundPreset.CUSTOM.id,
                              opacityPercent = 100,
                              darkOverlayPercent = 0,
                            )
                          }
                        var thumbnailImage by
                          remember {
                            mutableStateOf(
                              com.example.theme.CustomKeyboardBackgroundManager.getCachedRenderableImageBitmap(
                                config = previewConfigForSettingsCard,
                                targetWidthPx = 240,
                                targetHeightPx = 160,
                              )
                            )
                          }
                        LaunchedEffect(previewConfigForSettingsCard) {
                          thumbnailImage =
                            com.example.theme.CustomKeyboardBackgroundManager.getRenderableImageBitmapAsync(
                              context = context,
                              config = previewConfigForSettingsCard,
                              targetWidthPx = 240,
                              targetHeightPx = 160,
                            )
                        }

                        Column(
                          modifier =
                            Modifier.weight(1f)
                              .clip(RoundedCornerShape(12.dp))
                              .background(Color(0xFFF8FAFE))
                              .border(
                                BorderStroke(
                                  width = if (isCustomSelected) 2.5.dp else 1.dp,
                                  color = if (isCustomSelected) Color(0xFF16A34A) else LightCardBorder,
                                ),
                                shape = RoundedCornerShape(12.dp),
                              )
                              .clickable {
                                viewModel.setCustomBackgroundPreset(CustomBackgroundPreset.CUSTOM.id)
                                viewModel.setCustomBackgroundEnabled(true)
                              }
                              .padding(vertical = 10.dp, horizontal = 6.dp)
                              .testTag("card_preset_custom"),
                          horizontalAlignment = Alignment.CenterHorizontally,
                          verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                          Box(
                            modifier = Modifier.size(width = 64.dp, height = 40.dp),
                            contentAlignment = Alignment.Center,
                          ) {
                            val currentThumb = thumbnailImage
                            androidx.compose.foundation.Canvas(
                              modifier =
                                Modifier.fillMaxSize()
                                  .clip(RoundedCornerShape(6.dp))
                                  .background(Color(0xFF1E293B))
                                  .testTag("custom_bg_settings_preview"),
                            ) {
                              if (currentThumb != null) {
                                val alpha = (previewConfigForSettingsCard.opacityPercent / 100f).coerceIn(0f, 1f)
                                drawImage(
                                  image = currentThumb,
                                  dstSize =
                                    androidx.compose.ui.unit.IntSize(
                                      size.width.roundToInt(),
                                      size.height.roundToInt(),
                                    ),
                                  alpha = alpha,
                                )
                              }
                              val darkOverlayAlpha =
                                (previewConfigForSettingsCard.darkOverlayPercent / 100f).coerceIn(0f, 1f)
                              if (darkOverlayAlpha > 0f) {
                                drawRect(color = Color.Black.copy(alpha = darkOverlayAlpha))
                              }
                            }
                            if (currentThumb == null) {
                              Icon(
                                imageVector = Icons.Outlined.Image,
                                contentDescription = "My Photo",
                                tint = PrimaryRoyalBlue,
                                modifier = Modifier.size(28.dp),
                              )
                            }
                            if (isCustomSelected) {
                              Box(
                                modifier =
                                  Modifier.align(Alignment.Center)
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF16A34A)),
                                contentAlignment = Alignment.Center,
                              ) {
                                Icon(
                                  imageVector = Icons.Default.Check,
                                  contentDescription = "Active",
                                  tint = Color.White,
                                  modifier = Modifier.size(14.dp),
                                )
                              }
                            }
                          }
                          Text(
                            text = stringResource(R.string.label_my_photo_preset),
                            color = if (isCustomSelected) Color(0xFF16A34A) else TextPrimaryNavy,
                            fontSize = 11.sp,
                            fontWeight = if (isCustomSelected) FontWeight.Bold else FontWeight.Medium,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            maxLines = 2,
                          )
                        }
                      }
                    }

                    SettingsRowDivider(modifier = Modifier.padding(vertical = 10.dp))

                    // Customize Theme Header (Click to expand/collapse)
                    Row(
                      modifier =
                        Modifier.fillMaxWidth()
                          .clip(RoundedCornerShape(8.dp))
                          .clickable { isCustomBgCustomizeOpen = !isCustomBgCustomizeOpen }
                          .padding(vertical = 6.dp)
                          .testTag("button_customize_custom_background"),
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                      Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                      ) {
                        Box(
                          modifier =
                            Modifier.size(34.dp)
                              .clip(RoundedCornerShape(8.dp))
                              .background(Color(0xFFE8F5E9)),
                          contentAlignment = Alignment.Center,
                        ) {
                          Icon(
                            imageVector = Icons.Outlined.Tune,
                            contentDescription = "Tune",
                            tint = Color(0xFF2E7D32),
                            modifier = Modifier.size(18.dp),
                          )
                        }
                        Column {
                          Text(
                            text = stringResource(R.string.label_customize_background),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimaryNavy,
                          )
                          Text(
                            text = stringResource(R.string.subtitle_customize_background),
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondarySlate,
                          )
                        }
                      }
                      Icon(
                        imageVector =
                          if (isCustomBgCustomizeOpen) Icons.Outlined.ExpandLess
                          else Icons.Outlined.ExpandMore,
                        contentDescription = "Expand",
                        tint = TextSecondarySlate,
                      )
                    }

                    // Expandable Customization Sliders & Controls
                    if (isCustomBgCustomizeOpen || config.customBackgroundEnabled) {
                      Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                      ) {
                        // 1. Background Opacity Slider (0..100)
                        Column(modifier = Modifier.fillMaxWidth()) {
                          Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                          ) {
                            Text(
                              text = stringResource(R.string.label_custom_bg_opacity, config.customBackgroundOpacityPercent),
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.SemiBold,
                              color = TextPrimaryNavy,
                            )
                            Text(
                              text = "${config.customBackgroundOpacityPercent}%",
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.Bold,
                              color = PrimaryRoyalBlue,
                            )
                          }
                          Slider(
                            value = config.customBackgroundOpacityPercent.toFloat(),
                            onValueChange = { viewModel.setCustomBackgroundOpacity(it.roundToInt()) },
                            valueRange = 0f..100f,
                            colors = SliderDefaults.colors(thumbColor = PrimaryRoyalBlue, activeTrackColor = PrimaryRoyalBlue),
                            modifier = Modifier.fillMaxWidth().testTag("slider_custom_bg_opacity"),
                          )
                        }

                        // 2. Dark Overlay / Contrast Dimming Slider (0..100)
                        Column(modifier = Modifier.fillMaxWidth()) {
                          Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                          ) {
                            Text(
                              text = stringResource(R.string.label_custom_bg_dark_overlay, config.customBackgroundDarkOverlayPercent),
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.SemiBold,
                              color = TextPrimaryNavy,
                            )
                            Text(
                              text = "${config.customBackgroundDarkOverlayPercent}%",
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.Bold,
                              color = PrimaryRoyalBlue,
                            )
                          }
                          Slider(
                            value = config.customBackgroundDarkOverlayPercent.toFloat(),
                            onValueChange = { viewModel.setCustomBackgroundDarkOverlay(it.roundToInt()) },
                            valueRange = 0f..100f,
                            colors = SliderDefaults.colors(thumbColor = PrimaryRoyalBlue, activeTrackColor = PrimaryRoyalBlue),
                            modifier = Modifier.fillMaxWidth().testTag("slider_custom_bg_dark_overlay"),
                          )
                        }

                        // 3. Brightness Slider (10..150)
                        Column(modifier = Modifier.fillMaxWidth()) {
                          Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                          ) {
                            Text(
                              text = stringResource(R.string.label_custom_bg_brightness, config.customBackgroundBrightnessPercent),
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.SemiBold,
                              color = TextPrimaryNavy,
                            )
                            Text(
                              text = "${config.customBackgroundBrightnessPercent}%",
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.Bold,
                              color = PrimaryRoyalBlue,
                            )
                          }
                          Slider(
                            value = config.customBackgroundBrightnessPercent.toFloat(),
                            onValueChange = { viewModel.setCustomBackgroundBrightness(it.roundToInt()) },
                            valueRange = 10f..150f,
                            colors = SliderDefaults.colors(thumbColor = PrimaryRoyalBlue, activeTrackColor = PrimaryRoyalBlue),
                            modifier = Modifier.fillMaxWidth().testTag("slider_custom_bg_brightness"),
                          )
                        }

                        // 4. Background Blur Slider (0..100)
                        Column(modifier = Modifier.fillMaxWidth()) {
                          Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                          ) {
                            Text(
                              text = stringResource(R.string.label_custom_bg_blur, config.customBackgroundBlurPercent),
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.SemiBold,
                              color = TextPrimaryNavy,
                            )
                            Text(
                              text = "${config.customBackgroundBlurPercent}%",
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.Bold,
                              color = PrimaryRoyalBlue,
                            )
                          }
                          Slider(
                            value = config.customBackgroundBlurPercent.toFloat(),
                            onValueChange = { viewModel.setCustomBackgroundBlur(it.roundToInt()) },
                            valueRange = 0f..100f,
                            colors = SliderDefaults.colors(thumbColor = PrimaryRoyalBlue, activeTrackColor = PrimaryRoyalBlue),
                            modifier = Modifier.fillMaxWidth().testTag("slider_custom_bg_blur"),
                          )
                        }

                        // 5. Crop Position: Horizontal & Vertical Sliders
                        Column(modifier = Modifier.fillMaxWidth()) {
                          Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                          ) {
                            Text(
                              text = stringResource(R.string.label_custom_bg_position_h, config.customBackgroundHorizontalCropOffsetPercent),
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.SemiBold,
                              color = TextPrimaryNavy,
                            )
                            Text(
                              text = "${config.customBackgroundHorizontalCropOffsetPercent}%",
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.Bold,
                              color = PrimaryRoyalBlue,
                            )
                          }
                          Slider(
                            value = config.customBackgroundHorizontalCropOffsetPercent.toFloat(),
                            onValueChange = {
                              viewModel.setCustomBackgroundCropOffsets(
                                horizontalPercent = it.roundToInt(),
                                verticalPercent = config.customBackgroundVerticalCropOffsetPercent,
                              )
                            },
                            valueRange = 0f..100f,
                            colors = SliderDefaults.colors(thumbColor = PrimaryRoyalBlue, activeTrackColor = PrimaryRoyalBlue),
                            modifier = Modifier.fillMaxWidth().testTag("slider_custom_bg_h_offset"),
                          )
                        }

                        Column(modifier = Modifier.fillMaxWidth()) {
                          Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                          ) {
                            Text(
                              text = stringResource(R.string.label_custom_bg_position_v, config.customBackgroundVerticalCropOffsetPercent),
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.SemiBold,
                              color = TextPrimaryNavy,
                            )
                            Text(
                              text = "${config.customBackgroundVerticalCropOffsetPercent}%",
                              style = MaterialTheme.typography.bodySmall,
                              fontWeight = FontWeight.Bold,
                              color = PrimaryRoyalBlue,
                            )
                          }
                          Slider(
                            value = config.customBackgroundVerticalCropOffsetPercent.toFloat(),
                            onValueChange = {
                              viewModel.setCustomBackgroundCropOffsets(
                                horizontalPercent = config.customBackgroundHorizontalCropOffsetPercent,
                                verticalPercent = it.roundToInt(),
                              )
                            },
                            valueRange = 0f..100f,
                            colors = SliderDefaults.colors(thumbColor = PrimaryRoyalBlue, activeTrackColor = PrimaryRoyalBlue),
                            modifier = Modifier.fillMaxWidth().testTag("slider_custom_bg_v_offset"),
                          )
                        }

                        // Action Buttons: Reset to Default and Apply & Save
                        Row(
                          modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                          horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                          OutlinedButton(
                            onClick = { viewModel.resetCustomBackgroundToDefault() },
                            modifier = Modifier.weight(1f).testTag("button_custom_bg_reset"),
                            shape = RoundedCornerShape(8.dp),
                          ) {
                            Text(stringResource(R.string.label_custom_bg_reset_default))
                          }
                          Button(
                            onClick = { isCustomBgCustomizeOpen = false },
                            colors = ButtonDefaults.buttonColors(containerColor = PrimaryRoyalBlue),
                            modifier = Modifier.weight(1f).testTag("button_custom_bg_apply"),
                            shape = RoundedCornerShape(8.dp),
                          ) {
                            Text(stringResource(R.string.label_custom_bg_apply_save), color = Color.White)
                          }
                        }
                      }
                    }
                  }

                  Spacer(modifier = Modifier.height(14.dp))

                  // 1E. Live Interactive Keyboard Preview Card
                  SettingsDetailContainerCard(tag = "card_custom_bg_live_preview") {
                    Text(
                      text = stringResource(R.string.label_custom_bg_live_preview),
                      style = MaterialTheme.typography.labelLarge,
                      fontWeight = FontWeight.Bold,
                      color = PrimaryRoyalBlue,
                      modifier = Modifier.padding(top = 2.dp, bottom = 2.dp),
                    )
                    Text(
                      text = "Type on the preview below to test your custom background and translucent glass keys",
                      style = MaterialTheme.typography.bodySmall,
                      color = TextSecondarySlate,
                      modifier = Modifier.padding(bottom = 10.dp),
                    )

                    // Interactive Typing Output Display Box
                    val safeCursor = previewCursorPos.coerceIn(0, previewTypedText.length)
                    val displayWithCursor =
                      remember(previewTypedText, safeCursor) {
                        previewTypedText.substring(0, safeCursor) +
                          "|" +
                          previewTypedText.substring(safeCursor)
                      }
                    Row(
                      modifier =
                        Modifier.fillMaxWidth()
                          .padding(bottom = 10.dp)
                          .clip(RoundedCornerShape(10.dp))
                          .background(Color(0xFFF8FAFE))
                          .border(BorderStroke(1.dp, PrimaryBlueSoftBorder), shape = RoundedCornerShape(10.dp))
                          .padding(horizontal = 12.dp, vertical = 10.dp)
                          .testTag("preview_typing_output_box"),
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                      Box(modifier = Modifier.weight(1f)) {
                        if (previewTypedText.isEmpty()) {
                          Text(
                            text = "Tap keys below to test typing & deleting…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextSecondarySlate.copy(alpha = 0.65f),
                            modifier = Modifier.testTag("preview_typing_placeholder"),
                          )
                        } else {
                          Text(
                            text = displayWithCursor,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = TextPrimaryNavy,
                            modifier = Modifier.testTag("preview_typed_text"),
                          )
                        }
                      }
                      if (previewTypedText.isNotEmpty()) {
                        TextButton(
                          onClick = {
                            previewTypedText = ""
                            previewCursorPos = 0
                          },
                          contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                          modifier = Modifier.height(28.dp).testTag("preview_clear_text_button"),
                        ) {
                          Text(
                            text = "Clear",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = PrimaryRoyalBlue,
                          )
                        }
                      }
                    }

                    val activePreviewLang = previewLanguages[previewLangIndex % previewLanguages.size]
                    val insertPreviewText: (String) -> Unit = { str ->
                      val cur = previewCursorPos.coerceIn(0, previewTypedText.length)
                      previewTypedText =
                        previewTypedText.substring(0, cur) + str + previewTypedText.substring(cur)
                      previewCursorPos = (cur + str.length).coerceIn(0, previewTypedText.length)
                    }
                    val deletePreviewBeforeCursor: () -> Unit = {
                      val cur = previewCursorPos.coerceIn(0, previewTypedText.length)
                      if (cur > 0) {
                        val before = previewTypedText.substring(0, cur)
                        val deleteLen = com.example.emoji.EmojiTextUtil.calculateGraphemeLengthToDelete(before).coerceAtLeast(1)
                        val cutStart = (cur - deleteLen).coerceAtLeast(0)
                        previewTypedText =
                          previewTypedText.substring(0, cutStart) + previewTypedText.substring(cur)
                        previewCursorPos = cutStart
                      }
                    }

                    Box(
                      modifier =
                        Modifier.fillMaxWidth()
                          .clip(RoundedCornerShape(12.dp))
                          .border(BorderStroke(1.dp, LightCardBorder), shape = RoundedCornerShape(12.dp)),
                    ) {
                      val previewPalette = KeyboardThemeRepository.paletteFor(config.themePreset)
                      KeyboardSurface(
                        mode = previewMode,
                        shiftState = previewShiftState,
                        enterActionType = EnterActionType.DONE,
                        portraitHeightPercent = config.portraitHeightPercent,
                        landscapeHeightPercent = config.landscapeHeightPercent,
                        showNumberRow = config.showNumberRow,
                        showToolbar = config.showToolbar,
                        cutCopyPasteEnabled = config.cutCopyPasteEnabled,
                        activeLanguageLabel = activePreviewLang.spacebarLabel,
                        activeLanguageBadge = activePreviewLang.badgeLabel,
                        activeLanguageKind = activePreviewLang.kind,
                        palette = previewPalette,
                        clipboardEntries = emptyList(),
                        onKeyAction = { action ->
                          when (action) {
                            is KeyAction.CommitChar -> {
                              feedbackManager.trigger(KeyFeedbackType.CHARACTER)
                              val isShifted = previewShiftState != ShiftState.LOWERCASE
                              val ch = if (isShifted) action.uppercase else action.lowercase
                              insertPreviewText(ch)
                              if (previewShiftState == ShiftState.SHIFTED) {
                                previewShiftState = ShiftState.LOWERCASE
                              }
                            }
                            is KeyAction.Space -> {
                              feedbackManager.trigger(KeyFeedbackType.SPACE)
                              insertPreviewText(" ")
                            }
                            is KeyAction.Backspace -> {
                              feedbackManager.trigger(KeyFeedbackType.DELETE)
                              deletePreviewBeforeCursor()
                            }
                            is KeyAction.Enter -> {
                              feedbackManager.trigger(KeyFeedbackType.ENTER)
                              insertPreviewText("\n")
                            }
                            is KeyAction.Shift -> {
                              feedbackManager.trigger(KeyFeedbackType.FUNCTIONAL)
                              previewShiftState =
                                when (previewShiftState) {
                                  ShiftState.LOWERCASE -> ShiftState.SHIFTED
                                  ShiftState.SHIFTED -> ShiftState.CAPS_LOCK
                                  ShiftState.CAPS_LOCK -> ShiftState.LOWERCASE
                                }
                            }
                            is KeyAction.ModeAlphabet -> {
                              feedbackManager.trigger(KeyFeedbackType.FUNCTIONAL)
                              previewMode = KeyboardMode.ALPHABET
                            }
                            is KeyAction.ModeSymbolsPrimary -> {
                              feedbackManager.trigger(KeyFeedbackType.FUNCTIONAL)
                              previewMode = KeyboardMode.SYMBOLS_PRIMARY
                            }
                            is KeyAction.ModeSymbolsSecondary -> {
                              feedbackManager.trigger(KeyFeedbackType.FUNCTIONAL)
                              previewMode = KeyboardMode.SYMBOLS_SECONDARY
                            }
                            is KeyAction.ModeEmoji -> {
                              feedbackManager.trigger(KeyFeedbackType.FUNCTIONAL)
                              previewMode = KeyboardMode.EMOJI
                            }
                            is KeyAction.LanguageSwitch,
                            is KeyAction.SwipeSpaceLeft -> {
                              feedbackManager.trigger(KeyFeedbackType.FUNCTIONAL)
                              previewLangIndex = (previewLangIndex + 1) % previewLanguages.size
                            }
                            is KeyAction.SwipeSpaceRight -> {
                              feedbackManager.trigger(KeyFeedbackType.FUNCTIONAL)
                              previewLangIndex =
                                if (previewLangIndex <= 0) previewLanguages.size - 1
                                else previewLangIndex - 1
                            }
                            else -> {}
                          }
                        },
                        onCommitDirectText = { text ->
                          feedbackManager.trigger(KeyFeedbackType.CHARACTER)
                          insertPreviewText(text)
                        },
                        onSwitchLanguage = {
                          feedbackManager.trigger(KeyFeedbackType.FUNCTIONAL)
                          previewLangIndex = (previewLangIndex + 1) % previewLanguages.size
                        },
                        onMoveCursorLeft = {
                          feedbackManager.trigger(KeyFeedbackType.FUNCTIONAL)
                          if (previewCursorPos > 0) {
                            previewCursorPos -= 1
                          }
                        },
                        onMoveCursorRight = {
                          feedbackManager.trigger(KeyFeedbackType.FUNCTIONAL)
                          if (previewCursorPos < previewTypedText.length) {
                            previewCursorPos += 1
                          }
                        },
                        onCycleTheme = {
                          feedbackManager.trigger(KeyFeedbackType.FUNCTIONAL)
                          preferencesRepo.cycleThemePreset()
                        },
                        onTogglePinClip = {},
                        onDeleteClip = {},
                        onClearUnpinnedClips = {},
                        onOpenSettings = {},
                        rgbConfig = config.rgbConfig,
                        keyPressEffectConfig = config.keyPressEffectConfig,
                        customBackgroundConfig = config.customBackgroundConfig,
                        isKeyboardWindowVisible = true,
                      )
                    }
                  }
                }
              }

              SettingsCategory.TYPING_FEEDBACK -> {
                // Dedicated Screen 2: Typing & Feedback (Personal Learning + all existing controls)
                run {
                  SettingsDetailContainerCard(tag = "section_typing") {
                    // Personal Learning (Offline Encrypted Local Storage, Disabled by Default)
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_personal_learning),
                      subtitle = stringResource(R.string.subtitle_personal_learning),
                      checked = personalLearningConsent.isLearningEnabled,
                      onCheckedChange = viewModel::setPersonalLearningEnabled,
                      tag = "switch_personal_learning",
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    OutlinedButton(
                      onClick = {
                        viewModel.refreshPersonalLearningDashboard()
                        activeCategory = SettingsCategory.PERSONAL_LEARNING_DASHBOARD
                      },
                      modifier =
                        Modifier.fillMaxWidth()
                          .testTag("btn_open_personal_learning_dashboard"),
                      shape = RoundedCornerShape(12.dp),
                      border = BorderStroke(1.dp, PrimaryBlueSoftBorder),
                      colors =
                        ButtonDefaults.outlinedButtonColors(
                          containerColor = PrimaryBlueSoftBg,
                          contentColor = PrimaryRoyalBlue,
                        ),
                    ) {
                      Icon(
                        imageVector = Icons.Outlined.Tune,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                      )
                      Spacer(modifier = Modifier.width(8.dp))
                      Text(
                        text = stringResource(R.string.btn_open_personal_learning_dashboard),
                        fontWeight = FontWeight.Bold,
                      )
                    }

                    SettingsRowDivider(modifier = Modifier.padding(top = 10.dp))

                    // Smart Auto Suggestion
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_smart_suggestions),
                      subtitle = stringResource(R.string.subtitle_smart_suggestions),
                      checked = config.smartSuggestionsEnabled,
                      onCheckedChange = viewModel::setSmartSuggestionsEnabled,
                      tag = "switch_smart_suggestions",
                    )

                    SettingsRowDivider()

                    // Keypress Sound
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_sound_feedback),
                      subtitle = "Premium iPhone-style keyboard click sound",
                      checked = config.soundOnKeypress,
                      onCheckedChange = { isChecked ->
                        viewModel.setSoundOnKeypress(isChecked)
                        if (isChecked) {
                          feedbackManager.trigger(KeyFeedbackType.CHARACTER)
                        }
                      },
                      tag = "switch_sound_feedback",
                    )

                    SettingsRowDivider()

                    // Keypress Vibration
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_haptic_feedback),
                      subtitle = "Crisp, low-latency tactile vibration on key press",
                      checked = config.hapticFeedback,
                      onCheckedChange = { isChecked ->
                        viewModel.setHapticFeedback(isChecked)
                        if (isChecked) {
                          feedbackManager.trigger(KeyFeedbackType.CHARACTER)
                        }
                      },
                      tag = "switch_haptic_feedback",
                    )

                    SettingsRowDivider()

                    // Show Dedicated Number Row
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_number_row),
                      subtitle = "Display dedicated 1–0 row above QWERTY keys",
                      checked = config.showNumberRow,
                      onCheckedChange = viewModel::setShowNumberRow,
                      tag = "switch_number_row",
                    )

                    SettingsRowDivider()

                    // Show Quick Toolbar
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_show_toolbar),
                      subtitle = "Show quick bar for Clipboard, cursor movement, and theme switch",
                      checked = config.showToolbar,
                      onCheckedChange = viewModel::setShowToolbar,
                      tag = "switch_show_toolbar",
                    )

                    SettingsRowDivider()

                    // Cut Copy Paste Feature
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_cut_copy_paste),
                      subtitle = stringResource(R.string.subtitle_cut_copy_paste),
                      checked = config.cutCopyPasteEnabled,
                      onCheckedChange = viewModel::setCutCopyPasteEnabled,
                      tag = "switch_cut_copy_paste",
                    )

                    SettingsRowDivider()

                    // Auto-Capitalize Sentences
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_auto_caps),
                      subtitle = "Automatically shift at the start of sentences",
                      checked = config.autoCapitalize,
                      onCheckedChange = viewModel::setAutoCapitalize,
                      tag = "switch_auto_caps",
                    )

                    SettingsRowDivider()

                    // Double-Space Period
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_double_space_period),
                      subtitle = "Double-tap spacebar to insert a period followed by space",
                      checked = config.doubleSpacePeriod,
                      onCheckedChange = viewModel::setDoubleSpacePeriod,
                      tag = "switch_double_space_period",
                    )
                  }
                }
              }

              SettingsCategory.VOICE_TYPING -> {
                // Dedicated Screen 3: Voice Typing (V2 Engine Controls) (All 6 existing controls)
                run {
                  SettingsDetailContainerCard(tag = "section_voice_typing_v2") {
                    // Master Voice Input
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_voice_input),
                      subtitle = stringResource(R.string.subtitle_voice_input),
                      checked = config.voiceInputEnabled,
                      onCheckedChange = viewModel::setVoiceInputEnabled,
                      tag = "switch_voice_input",
                    )

                    SettingsRowDivider()

                    // Voice Recognition Engine Mode (Auto / Online toggle)
                    Text(
                      text = stringResource(R.string.label_voice_recognition_mode),
                      style = MaterialTheme.typography.bodyMedium,
                      fontWeight = FontWeight.SemiBold,
                      color = TextPrimaryNavy,
                      modifier = Modifier.padding(top = 10.dp, bottom = 4.dp),
                    )
                    Row(
                      modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                      horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                      VoiceRecognitionMode.entries.forEach { mode ->
                        val isSelected = config.voiceRecognitionMode == mode
                        OutlinedButton(
                          onClick = { viewModel.setVoiceRecognitionMode(mode) },
                          modifier = Modifier.weight(1f).testTag("voice_mode_${mode.id}"),
                          shape = RoundedCornerShape(10.dp),
                          border =
                            BorderStroke(
                              width = if (isSelected) 1.5.dp else 1.dp,
                              color = if (isSelected) PrimaryRoyalBlue else LightCardBorder,
                            ),
                          colors =
                            if (isSelected) {
                              ButtonDefaults.outlinedButtonColors(
                                containerColor = PrimaryBlueSoftBg,
                                contentColor = PrimaryRoyalBlue,
                              )
                            } else {
                              ButtonDefaults.outlinedButtonColors(
                                containerColor = Color(0xFFF8FAFE),
                                contentColor = TextSecondarySlate,
                              )
                            },
                          contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        ) {
                          Text(
                            text = mode.displayName,
                            fontSize = 12.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                          )
                        }
                      }
                    }
                    Text(
                      text =
                        when (config.voiceRecognitionMode) {
                          VoiceRecognitionMode.AUTOMATIC ->
                            "Automatic: Uses Google Online Speech Recognition with intelligent offline fallback."
                          VoiceRecognitionMode.ONLINE_ONLY ->
                            "Online Only: Forces online recognition with Google speech services."
                        },
                      style = MaterialTheme.typography.bodySmall,
                      color = TextSecondarySlate,
                      modifier = Modifier.padding(bottom = 10.dp),
                    )

                    SettingsRowDivider()

                    // Smart Noise Cancellation
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_voice_noise_cancellation),
                      subtitle = stringResource(R.string.subtitle_voice_noise_cancellation),
                      checked = config.voiceNoiseCancellation,
                      onCheckedChange = viewModel::setVoiceNoiseCancellation,
                      tag = "switch_voice_noise_cancellation",
                    )

                    SettingsRowDivider()

                    // Bengali-First Voice Enhancement
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_voice_enhancement),
                      subtitle = stringResource(R.string.subtitle_voice_enhancement),
                      checked = config.voiceEnhancement,
                      onCheckedChange = viewModel::setVoiceEnhancement,
                      tag = "switch_voice_enhancement",
                    )

                    SettingsRowDivider()

                    // Auto-Punctuation
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_auto_punctuation),
                      subtitle = stringResource(R.string.subtitle_auto_punctuation),
                      checked = config.voiceAutoPunctuation,
                      onCheckedChange = viewModel::setVoiceAutoPunctuation,
                      tag = "switch_auto_punctuation",
                    )

                    SettingsRowDivider()

                    // Audio Waveform & Haptics
                    SettingsSwitchRow(
                      label = stringResource(R.string.label_audio_waveform_haptics),
                      subtitle = stringResource(R.string.subtitle_audio_waveform_haptics),
                      checked = config.voiceWaveformAndHaptics,
                      onCheckedChange = viewModel::setVoiceWaveformAndHaptics,
                      tag = "switch_audio_waveform_haptics",
                    )
                  }
                }
              }

              SettingsCategory.APP_UPDATES -> {
                // Dedicated Screen 4: App Updates
                run {
                  AppUpdateSection(
                    updateState = updateState,
                    onCheckForUpdates = { viewModel.checkForUpdates(isAutomatic = false) },
                    onStartDownload = { release -> viewModel.startDownload(context, release) },
                    onInstall = { apkPath ->
                      if (ApkInstallerHelper.canRequestPackageInstalls(context)) {
                        viewModel.installDownloadedApk(context, apkPath)
                      } else {
                        val intent = ApkInstallerHelper.createInstallUnknownAppsIntent(context)
                        runCatching { context.startActivity(intent) }
                          .onFailure { err ->
                            viewModel.reportInstallError(
                              err.localizedMessage
                                ?: "Unable to open permission settings for APK installation"
                            )
                          }
                      }
                    },
                  )
                }
              }

              SettingsCategory.PERSONAL_LEARNING_DASHBOARD -> {
                PersonalLearningDashboardScreen(viewModel = viewModel)
              }
            }

            Spacer(modifier = Modifier.height(16.dp))
          }
        }
      }
    }
  }
}

@Composable
private fun CategoryDetailHeader(
  title: String,
  subtitle: String,
  icon: ImageVector,
  onBackClick: () -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth().testTag("category_detail_header"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Row(
      modifier = Modifier.weight(1f),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      IconButton(
        onClick = onBackClick,
        modifier =
          Modifier.size(40.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(LightCardWhite)
            .border(1.dp, LightCardBorder, RoundedCornerShape(12.dp))
            .testTag("btn_category_back"),
      ) {
        Icon(
          imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
          contentDescription = "Back",
          tint = PrimaryRoyalBlue,
          modifier = Modifier.size(20.dp),
        )
      }

      Box(
        modifier =
          Modifier.size(40.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(BlueIconGradient),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = icon,
          contentDescription = null,
          tint = Color.White,
          modifier = Modifier.size(20.dp),
        )
      }

      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = title,
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.ExtraBold,
          color = TextPrimaryNavy,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodySmall,
          color = TextSecondarySlate,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
private fun SettingsDashboardCategoryCard(
  title: String,
  subtitle: String,
  icon: ImageVector,
  tag: String,
  onClick: () -> Unit,
) {
  Card(
    modifier =
      Modifier.fillMaxWidth()
        .shadow(
          elevation = 6.dp,
          shape = RoundedCornerShape(18.dp),
          spotColor = PrimaryRoyalBlue.copy(alpha = 0.12f),
          ambientColor = PrimaryRoyalBlue.copy(alpha = 0.08f),
        )
        .clip(RoundedCornerShape(18.dp))
        .clickable(onClick = onClick)
        .testTag(tag),
    shape = RoundedCornerShape(18.dp),
    colors = CardDefaults.cardColors(containerColor = LightCardWhite),
    border = BorderStroke(1.dp, LightCardBorder),
  ) {
    Row(
      modifier =
        Modifier.fillMaxWidth()
          .padding(horizontal = 16.dp, vertical = 16.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Row(
        modifier = Modifier.weight(1f).padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        Box(
          modifier =
            Modifier.size(46.dp)
              .shadow(
                elevation = 4.dp,
                shape = RoundedCornerShape(13.dp),
                spotColor = PrimaryRoyalBlue.copy(alpha = 0.25f),
              )
              .clip(RoundedCornerShape(13.dp))
              .background(BlueIconGradient),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            imageVector = icon,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(23.dp),
          )
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
          Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = TextPrimaryNavy,
          )
          Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondarySlate,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      Box(
        modifier =
          Modifier.size(34.dp)
            .clip(CircleShape)
            .background(PrimaryBlueSoftBg),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
          contentDescription = null,
          tint = PrimaryRoyalBlue,
          modifier = Modifier.size(20.dp),
        )
      }
    }
  }
}

@Composable
private fun SettingsDetailContainerCard(
  tag: String,
  content: @Composable () -> Unit,
) {
  Card(
    modifier =
      Modifier.fillMaxWidth()
        .shadow(
          elevation = 6.dp,
          shape = RoundedCornerShape(18.dp),
          spotColor = PrimaryRoyalBlue.copy(alpha = 0.12f),
          ambientColor = PrimaryRoyalBlue.copy(alpha = 0.08f),
        )
        .testTag(tag),
    shape = RoundedCornerShape(18.dp),
    colors = CardDefaults.cardColors(containerColor = LightCardWhite),
    border = BorderStroke(1.dp, LightCardBorder),
  ) {
    Column(
      modifier =
        Modifier.fillMaxWidth()
          .padding(horizontal = 16.dp, vertical = 16.dp),
    ) {
      content()
    }
  }
}

@Composable
private fun AppUpdateSection(
  updateState: UpdateUiState,
  onCheckForUpdates: () -> Unit,
  onStartDownload: (GitHubReleaseInfo) -> Unit,
  onInstall: (String) -> Unit,
) {
  val context = LocalContext.current
  val currentVersionName = BuildConfig.VERSION_NAME
  val currentVersionCode = BuildConfig.VERSION_CODE

  SettingsDetailContainerCard(
    tag = "section_app_updates",
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text =
            stringResource(
              R.string.update_current_version,
              currentVersionName,
              currentVersionCode,
            ),
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.SemiBold,
          color = TextPrimaryNavy,
        )
        Text(
          text = "Direct APK updates from GitHub Releases",
          style = MaterialTheme.typography.bodySmall,
          color = TextSecondarySlate,
        )
      }

      if (updateState is UpdateUiState.Checking) {
        CircularProgressIndicator(
          modifier = Modifier.size(20.dp),
          strokeWidth = 2.dp,
          color = PrimaryRoyalBlue,
        )
      }
    }

    when (updateState) {
      is UpdateUiState.Idle -> {
        Button(
          onClick = onCheckForUpdates,
          modifier = Modifier.fillMaxWidth().testTag("check_updates_button"),
          shape = RoundedCornerShape(12.dp),
          colors = ButtonDefaults.buttonColors(containerColor = PrimaryRoyalBlue),
        ) {
          Icon(
            imageVector = Icons.Outlined.Refresh,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = stringResource(R.string.update_btn_check),
            fontWeight = FontWeight.SemiBold,
          )
        }
      }

      is UpdateUiState.Checking -> {
        Card(
          modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
          shape = RoundedCornerShape(10.dp),
          colors = CardDefaults.cardColors(containerColor = PrimaryBlueSoftBg),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            CircularProgressIndicator(
              modifier = Modifier.size(18.dp),
              strokeWidth = 2.dp,
              color = PrimaryRoyalBlue,
            )
            Text(
              text = stringResource(R.string.update_checking),
              style = MaterialTheme.typography.bodyMedium,
              color = TextPrimaryNavy,
            )
          }
        }
      }

      is UpdateUiState.UpToDate -> {
        Card(
          modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("card_up_to_date"),
          shape = RoundedCornerShape(10.dp),
          colors = CardDefaults.cardColors(containerColor = EnabledGreenSoftBg),
          border = BorderStroke(1.dp, EnabledGreenBorder),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.CheckCircleOutline,
              contentDescription = null,
              tint = EnabledCheckGreen,
              modifier = Modifier.size(20.dp),
            )
            Text(
              text = stringResource(R.string.update_up_to_date),
              style = MaterialTheme.typography.bodyMedium,
              fontWeight = FontWeight.Medium,
              color = TextPrimaryNavy,
            )
          }
        }

        OutlinedButton(
          onClick = onCheckForUpdates,
          modifier =
            Modifier.fillMaxWidth()
              .padding(top = 8.dp)
              .testTag("check_updates_again_button"),
          shape = RoundedCornerShape(12.dp),
          border = BorderStroke(1.dp, PrimaryBlueSoftBorder),
          colors =
            ButtonDefaults.outlinedButtonColors(
              containerColor = PrimaryBlueSoftBg.copy(alpha = 0.5f),
              contentColor = PrimaryRoyalBlue,
            ),
        ) {
          Icon(
            imageVector = Icons.Outlined.Refresh,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(
            text = stringResource(R.string.update_btn_check),
            fontWeight = FontWeight.SemiBold,
          )
        }
      }

      is UpdateUiState.UpdateAvailable -> {
        val release = updateState.releaseInfo
        Card(
          modifier =
            Modifier.fillMaxWidth()
              .padding(vertical = 4.dp)
              .testTag("card_update_available"),
          shape = RoundedCornerShape(12.dp),
          colors = CardDefaults.cardColors(containerColor = PrimaryBlueSoftBg),
          border = BorderStroke(1.5.dp, PrimaryRoyalBlue),
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Box(
                modifier =
                  Modifier.size(8.dp)
                    .clip(CircleShape)
                    .background(PrimaryRoyalBlue)
              )
              Text(
                text = stringResource(R.string.update_available),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = PrimaryRoyalBlue,
              )
            }

            Text(
              text =
                stringResource(
                  R.string.update_latest_version,
                  release.versionName,
                  release.versionCode,
                ),
              style = MaterialTheme.typography.bodyMedium,
              fontWeight = FontWeight.SemiBold,
              color = TextPrimaryNavy,
            )

            if (release.releaseNotes.isNotBlank()) {
              Text(
                text =
                  release.releaseNotes.take(180) +
                    if (release.releaseNotes.length > 180) "…" else "",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondarySlate,
              )
            }

            Button(
              onClick = { onStartDownload(release) },
              modifier = Modifier.fillMaxWidth().testTag("update_now_button"),
              shape = RoundedCornerShape(10.dp),
              colors = ButtonDefaults.buttonColors(containerColor = PrimaryRoyalBlue),
            ) {
              Icon(
                imageVector = Icons.Outlined.ArrowDownward,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text(
                text = stringResource(R.string.update_btn_update_now),
                fontWeight = FontWeight.Bold,
              )
            }
          }
        }
      }

      is UpdateUiState.Downloading -> {
        Card(
          modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("card_downloading"),
          shape = RoundedCornerShape(12.dp),
          colors = CardDefaults.cardColors(containerColor = PrimaryBlueSoftBg),
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                text =
                  if (updateState.progressPercent >= 0) {
                    stringResource(R.string.update_downloading, updateState.progressPercent)
                  } else {
                    "Downloading update…"
                  },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimaryNavy,
              )
              Text(
                text = "${updateState.progressPercent.coerceAtLeast(0)}%",
                style = MaterialTheme.typography.bodySmall,
                color = PrimaryRoyalBlue,
                fontWeight = FontWeight.Bold,
              )
            }

            if (updateState.progressPercent >= 0) {
              LinearProgressIndicator(
                progress = { updateState.progressPercent / 100f },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = PrimaryRoyalBlue,
              )
            } else {
              LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = PrimaryRoyalBlue,
              )
            }
          }
        }
      }

      is UpdateUiState.ReadyToInstall -> {
        Card(
          modifier =
            Modifier.fillMaxWidth()
              .padding(vertical = 4.dp)
              .testTag("card_ready_to_install"),
          shape = RoundedCornerShape(12.dp),
          colors = CardDefaults.cardColors(containerColor = EnabledGreenSoftBg),
          border = BorderStroke(1.5.dp, EnabledCheckGreen),
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Icon(
                imageVector = Icons.Outlined.SystemUpdate,
                contentDescription = null,
                tint = EnabledCheckGreen,
                modifier = Modifier.size(20.dp),
              )
              Text(
                text = "Update verified and ready to install",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = TextPrimaryNavy,
              )
            }

            Text(
              text =
                "Version: ${updateState.releaseInfo.versionName} (${updateState.releaseInfo.versionCode})",
              style = MaterialTheme.typography.bodyMedium,
              color = TextSecondarySlate,
            )

            Button(
              onClick = { onInstall(updateState.apkFilePath) },
              modifier = Modifier.fillMaxWidth().testTag("install_update_button"),
              shape = RoundedCornerShape(10.dp),
              colors = ButtonDefaults.buttonColors(containerColor = EnabledCheckGreen),
            ) {
              Icon(
                imageVector = Icons.Outlined.SystemUpdate,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text(
                text = stringResource(R.string.update_btn_install),
                fontWeight = FontWeight.Bold,
              )
            }
          }
        }
      }

      is UpdateUiState.Error -> {
        Card(
          modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("card_update_error"),
          shape = RoundedCornerShape(10.dp),
          colors =
            CardDefaults.cardColors(
              containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
            ),
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.ErrorOutline,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.error,
              modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = updateState.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
              )
            }
          }
        }

        if (updateState.canRetry) {
          OutlinedButton(
            onClick = onCheckForUpdates,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp).testTag("retry_update_button"),
            shape = RoundedCornerShape(10.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Refresh,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = stringResource(R.string.update_btn_retry))
          }
        }

        if (!updateState.fallbackMirrorUrl.isNullOrBlank()) {
          TextButton(
            onClick = {
              val mirrorIntent =
                Intent(Intent.ACTION_VIEW, Uri.parse(updateState.fallbackMirrorUrl)).apply {
                  addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
              runCatching { context.startActivity(mirrorIntent) }
            },
            modifier = Modifier.fillMaxWidth().testTag("fallback_mirror_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.ArrowDownward,
              contentDescription = null,
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(text = "Download via Mirror (GoFile)")
          }
        }
      }
    }
  }
}

@Composable
private fun ImeActivationCard(
  imeStatus: ImeSystemStatus,
  onEnableClick: () -> Unit,
  onSelectClick: () -> Unit,
) {
  val isEnabled = imeStatus.isEnabled
  val isSelected = imeStatus.isSelected
  val isFullyReady = isEnabled && isSelected

  Card(
    modifier =
      Modifier.fillMaxWidth()
        .shadow(
          elevation = 6.dp,
          shape = RoundedCornerShape(18.dp),
          spotColor = PrimaryRoyalBlue.copy(alpha = 0.14f),
        )
        .testTag("ime_activation_card"),
    shape = RoundedCornerShape(18.dp),
    colors = CardDefaults.cardColors(containerColor = LightCardWhite),
    border =
      BorderStroke(
        width = 1.dp,
        color = if (isFullyReady) EnabledGreenBorder else PrimaryBlueSoftBorder,
      ),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Row(
        modifier =
          Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (isFullyReady) EnabledGreenSoftBg else PrimaryBlueSoftBg)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = if (isEnabled) Icons.Filled.CheckCircle else Icons.Outlined.Keyboard,
          contentDescription = null,
          tint = if (isEnabled) EnabledCheckGreen else PrimaryRoyalBlue,
          modifier = Modifier.size(22.dp),
        )
        Text(
          text =
            when {
              isFullyReady -> stringResource(R.string.status_ime_ready)
              !isEnabled -> stringResource(R.string.status_ime_not_enabled)
              else -> stringResource(R.string.status_ime_not_selected)
            },
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.SemiBold,
          color = TextPrimaryNavy,
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        OutlinedButton(
          onClick = onEnableClick,
          modifier = Modifier.weight(1f).testTag("btn_enable_ime"),
          shape = RoundedCornerShape(12.dp),
          border =
            BorderStroke(
              width = 1.dp,
              color = if (isEnabled) EnabledGreenBorder else PrimaryBlueSoftBorder,
            ),
          colors =
            ButtonDefaults.outlinedButtonColors(
              containerColor = if (isEnabled) EnabledGreenSoftBg else PrimaryBlueSoftBg.copy(alpha = 0.45f),
              contentColor = TextPrimaryNavy,
            ),
          contentPadding = PaddingValues(horizontal = 12.dp, vertical = 11.dp),
        ) {
          Icon(
            imageVector = if (isEnabled) Icons.Filled.CheckCircle else Icons.Outlined.Keyboard,
            contentDescription = null,
            tint = if (isEnabled) EnabledCheckGreen else PrimaryRoyalBlue,
            modifier = Modifier.size(16.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(
            text = stringResource(R.string.btn_enable_ime),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
          )
        }

        Button(
          onClick = onSelectClick,
          modifier = Modifier.weight(1f).testTag("btn_select_ime"),
          shape = RoundedCornerShape(12.dp),
          contentPadding = PaddingValues(horizontal = 12.dp, vertical = 11.dp),
          colors =
            ButtonDefaults.buttonColors(
              containerColor = PrimaryRoyalBlue,
              contentColor = Color.White,
            ),
        ) {
          Icon(
            imageVector = if (isSelected) Icons.Filled.CheckCircle else Icons.Outlined.SwapHoriz,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(16.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(
            text = stringResource(R.string.btn_select_ime),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
          )
        }
      }
    }
  }
}

@Composable
private fun SettingsRowDivider(modifier: Modifier = Modifier) {
  HorizontalDivider(
    modifier = modifier,
    color = LightCardBorder.copy(alpha = 0.75f),
  )
}

@Composable
private fun SettingsSwitchRow(
  label: String,
  subtitle: String? = null,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
  tag: String,
) {
  Row(
    modifier =
      Modifier.fillMaxWidth()
        .clip(RoundedCornerShape(10.dp))
        .clickable { onCheckedChange(!checked) }
        .padding(vertical = 10.dp)
        .testTag(tag),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Column(
      modifier = Modifier.weight(1f).padding(end = 16.dp),
      verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      Text(
        text = label,
        style = MaterialTheme.typography.bodyLarge,
        fontWeight = FontWeight.SemiBold,
        color = TextPrimaryNavy,
      )
      if (!subtitle.isNullOrBlank()) {
        Text(
          text = subtitle,
          style = MaterialTheme.typography.bodySmall,
          color = TextSecondarySlate,
        )
      }
    }
    Switch(
      checked = checked,
      onCheckedChange = onCheckedChange,
      colors =
        SwitchDefaults.colors(
          checkedThumbColor = Color.White,
          checkedTrackColor = PrimaryRoyalBlue,
          uncheckedThumbColor = Color.White,
          uncheckedTrackColor = Color(0xFFCBD5E1),
          uncheckedBorderColor = Color.Transparent,
        ),
    )
  }
}

@Composable
private fun HeightPreferenceRow(
  title: String,
  percentValue: Int,
  onClick: () -> Unit,
  tag: String,
) {
  Row(
    modifier =
      Modifier.fillMaxWidth()
        .clip(RoundedCornerShape(10.dp))
        .clickable(onClick = onClick)
        .padding(vertical = 10.dp)
        .testTag(tag),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
      Text(
        text = title,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.SemiBold,
        color = TextPrimaryNavy,
      )
      Text(
        text = "$percentValue%",
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondarySlate,
      )
    }
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Text(
        text = "$percentValue%",
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        color = PrimaryRoyalBlue,
      )
      Icon(
        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
        contentDescription = null,
        tint = PrimaryRoyalBlue,
        modifier = Modifier.size(18.dp),
      )
    }
  }
}

@Composable
private fun KeyboardHeightDialog(
  title: String,
  initialPercent: Int,
  onDismissCancel: () -> Unit,
  onConfirmOk: (Int) -> Unit,
) {
  var sliderValue by
    remember(initialPercent) { mutableFloatStateOf(initialPercent.toFloat()) }
  val displayedPercent = sliderValue.roundToInt()

  AlertDialog(
    onDismissRequest = onDismissCancel,
    containerColor = LightCardWhite,
    title = {
      Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = TextPrimaryNavy,
      )
    },
    text = {
      Column(
        modifier = Modifier.fillMaxWidth().testTag("height_slider_dialog"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          text = "$displayedPercent%",
          style = MaterialTheme.typography.headlineSmall,
          fontWeight = FontWeight.Bold,
          color = PrimaryRoyalBlue,
          modifier = Modifier.testTag("height_dialog_percent_text"),
        )
        Slider(
          value = sliderValue,
          onValueChange = { sliderValue = it },
          valueRange =
            KeyboardHeightBounds.MIN_PERCENT.toFloat()..KeyboardHeightBounds.MAX_PERCENT.toFloat(),
          colors =
            SliderDefaults.colors(
              thumbColor = PrimaryRoyalBlue,
              activeTrackColor = PrimaryRoyalBlue,
              inactiveTrackColor = PrimaryBlueSoftBorder,
            ),
          modifier = Modifier.fillMaxWidth().testTag("height_dialog_slider"),
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = "${KeyboardHeightBounds.MIN_PERCENT}%",
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondarySlate,
          )
          Text(
            text = "${KeyboardHeightBounds.MAX_PERCENT}%",
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondarySlate,
          )
        }
      }
    },
    dismissButton = {
      TextButton(
        onClick = onDismissCancel,
        modifier = Modifier.testTag("height_dialog_cancel_button"),
      ) {
        Text(text = stringResource(R.string.dialog_cancel), color = TextSecondarySlate)
      }
    },
    confirmButton = {
      TextButton(
        onClick = { onConfirmOk(displayedPercent) },
        modifier = Modifier.testTag("height_dialog_ok_button"),
      ) {
        Text(
          text = stringResource(R.string.dialog_ok),
          color = PrimaryRoyalBlue,
          fontWeight = FontWeight.Bold,
        )
      }
    },
  )
}

@Composable
private fun InAppUpdateBanner(
  release: GitHubReleaseInfo,
  onUpdateNow: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Card(
    modifier = modifier.fillMaxWidth().testTag("in_app_update_banner"),
    shape = RoundedCornerShape(16.dp),
    colors = CardDefaults.cardColors(containerColor = PrimaryBlueSoftBg),
    border = BorderStroke(1.dp, PrimaryBlueSoftBorder),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Box(
          modifier =
            Modifier.size(38.dp)
              .clip(CircleShape)
              .background(BlueIconGradient),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            imageVector = Icons.Outlined.SystemUpdate,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
          )
        }
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "Update Available: Version ${release.versionName}",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = PrimaryRoyalBlue,
            modifier = Modifier.testTag("text_banner_update_title"),
          )
          Text(
            text = "Notifications are disabled. Version ${release.versionName} is ready to download.",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondarySlate,
            modifier = Modifier.testTag("text_banner_update_subtitle"),
          )
        }
      }

      Button(
        onClick = onUpdateNow,
        modifier = Modifier.fillMaxWidth().testTag("btn_banner_update_now"),
        shape = RoundedCornerShape(10.dp),
        colors =
          ButtonDefaults.buttonColors(
            containerColor = PrimaryRoyalBlue,
            contentColor = Color.White,
          ),
      ) {
        Icon(
          imageVector = Icons.Outlined.ArrowDownward,
          contentDescription = null,
          modifier = Modifier.size(16.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(text = "Update Now", fontWeight = FontWeight.SemiBold)
      }
    }
  }
}
