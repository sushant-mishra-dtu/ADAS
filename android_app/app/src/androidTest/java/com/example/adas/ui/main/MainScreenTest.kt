package com.example.adas.ui.main

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.example.adas.PermissionScreen
import com.example.adas.theme.ADASTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** UI tests for the camera permission fallback screen. */
class MainScreenTest {

  @get:Rule val composeTestRule = createAndroidComposeRule<ComponentActivity>()

  @Before
  fun setup() {
    composeTestRule.setContent { ADASTheme { PermissionScreen({}, {}, {}) } }
  }

  @Test
  fun permissionPrompt_exists() {
    composeTestRule.onNodeWithText("Allow camera access").assertExists()
    composeTestRule.onNodeWithText(
      "Camera access"
    ).assertExists()
  }
}
