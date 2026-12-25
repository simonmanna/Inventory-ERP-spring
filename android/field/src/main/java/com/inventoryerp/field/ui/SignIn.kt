package com.inventoryerp.field.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.inventoryerp.field.BuildConfig
import com.inventoryerp.field.R
import com.inventoryerp.field.data.ApiException
import com.inventoryerp.field.data.Person
import com.inventoryerp.field.data.ServerAddress
import com.inventoryerp.field.data.SignIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.IOException

/** [known]: the session of this person ran out; only their password is asked, since the phone holds their work. */
@Composable
fun SignInScreen(actions: Actions, known: Person?, emptied: Boolean, done: () -> Unit) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var server by rememberSaveable { mutableStateOf(known?.server ?: BuildConfig.SERVER_URL) }
    var company by rememberSaveable { mutableStateOf(known?.organization.orEmpty()) }
    var email by rememberSaveable { mutableStateOf(known?.email.orEmpty()) }
    // Never in the saved state: that is written outside the encrypted store
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var step by remember { mutableStateOf<SignIn.Code?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun run(work: suspend () -> SignIn) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                when (val r = work()) {
                    is SignIn.Code -> step = r
                    SignIn.Done -> {
                        actions.send()
                        done()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                error = e.message
            } catch (e: IOException) {
                error = resources.getString(R.string.no_connection)
            } catch (e: Exception) {
                error = e.message ?: resources.getString(R.string.went_wrong)
            } finally {
                busy = false
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
        if (emptied) Note(stringResource(R.string.emptied))
        val waiting = step
        if (waiting == null) {
            if (known == null) {
                Field(stringResource(R.string.server), server) { server = it }
                Field(stringResource(R.string.company_code), company) { company = it }
                Field(stringResource(R.string.email), email) { email = it }
            } else {
                Text(stringResource(R.string.sign_in_again, known.name))
            }
            OutlinedTextField(
                password, { password = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.password)) }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                shape = MaterialTheme.shapes.medium,
            )
        } else {
            Text(stringResource(R.string.code_text))
            OutlinedTextField(
                code, { code = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.code)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), shape = MaterialTheme.shapes.medium,
            )
        }
        error?.let { Note(it, Tone.STOP) }
        BigButton(
            stringResource(if (busy) R.string.one_moment else R.string.sign_in),
            !busy && if (waiting != null) code.isNotBlank() else server.isNotBlank() && company.isNotBlank() && email.isNotBlank() && password.isNotEmpty(),
        ) {
            when {
                waiting != null -> run { actions.shop.phone.code(waiting, code); SignIn.Done }
                ServerAddress.of(server) == null -> error = resources.getString(R.string.https_only)
                else -> run { actions.shop.phone.signIn(server.trim(), company, email, password) }
            }
        }
    }
}
