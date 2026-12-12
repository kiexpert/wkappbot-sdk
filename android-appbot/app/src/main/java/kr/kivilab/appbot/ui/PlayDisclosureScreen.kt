package kr.kivilab.appbot.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.R

/**
 * Google Play build only: the PROMINENT DISCLOSURE for the Accessibility API, shown before anything else and before the accessibility settings
 * intent. It states what is read, what is done, why, that nothing is sold or shared, and how to stop; "Agree" is a user action, "Decline" closes the app.
 * The wording is the owner's draft (docs/play/disclosure-screen.md); the strings live in strings_play_disclosure.xml.
 */
@Composable
fun PlayDisclosureScreen(onAgree: () -> Unit, onDecline: () -> Unit) {
    Scaffold { padding ->
        Column(modifier = Modifier.padding(padding)) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { Text(stringResource(R.string.play_disclosure_title), style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("play_disclosure_title")) }
                item { Text(stringResource(R.string.play_disclosure_body), style = MaterialTheme.typography.bodyMedium) }
                item { Text(stringResource(R.string.play_disclosure_reads), style = MaterialTheme.typography.bodyMedium) }
                item { Text(stringResource(R.string.play_disclosure_acts), style = MaterialTheme.typography.bodyMedium) }
                item { Text(stringResource(R.string.play_disclosure_data), style = MaterialTheme.typography.bodyMedium) }
                item { Text(stringResource(R.string.play_disclosure_stop), style = MaterialTheme.typography.bodySmall) }
            }
            HorizontalDivider()
            Button(onClick = onAgree, modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp).testTag("play_disclosure_agree")) {
                Text(stringResource(R.string.play_disclosure_agree))
            }
            OutlinedButton(onClick = onDecline, modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("play_disclosure_decline")) {
                Text(stringResource(R.string.play_disclosure_decline))
            }
        }
    }
}
