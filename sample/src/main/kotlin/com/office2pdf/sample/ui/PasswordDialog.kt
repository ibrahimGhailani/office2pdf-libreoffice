/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.sample.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.office2pdf.sample.PasswordPrompt

/**
 * Password prompt with an explicit retry message.
 *
 * It opens only when LibreOfficeKit actually reports the document as protected,
 * and it keeps the "that password didn't work" state separate from the first
 * ask so the second attempt reads as a correction rather than an error page.
 */
@Composable
fun PasswordDialog(prompt: PasswordPrompt, onSubmit: (String?) -> Unit) {
    var password by remember(prompt.attempt) { mutableStateOf("") }
    val focus = remember { FocusRequester() }

    LaunchedEffect(prompt.attempt) { focus.requestFocus() }

    fun submit() {
        if (password.isNotEmpty()) onSubmit(password)
    }

    AlertDialog(
        onDismissRequest = { onSubmit(null) },
        containerColor = Bench.panel,
        titleContentColor = Bench.bone,
        textContentColor = Bench.muted,
        shape = RoundedCornerShape(3.dp),
        title = {
            Text(
                if (prompt.wrongPassword) "Try another password" else "This document is locked",
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column {
                Text(
                    if (prompt.wrongPassword) {
                        "That password didn't open it. Check the password and try again."
                    } else {
                        "Enter the password for this document. It is only used on this device."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(16.dp))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    label = { Text("Password", style = MaterialTheme.typography.labelSmall) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focus),
                    shape = RoundedCornerShape(2.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Bench.hotInk,
                        unfocusedBorderColor = Bench.hairline,
                        cursorColor = Bench.hotInk,
                        focusedTextColor = Bench.bone,
                        unfocusedTextColor = Bench.bone,
                        focusedLabelColor = Bench.hotInk,
                        unfocusedLabelColor = Bench.muted,
                    ),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { submit() }, enabled = password.isNotEmpty()) {
                Text(
                    "Open document",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (password.isNotEmpty()) Bench.hotInk else Bench.muted,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = { onSubmit(null) }) {
                Text("Cancel", style = MaterialTheme.typography.labelLarge, color = Bench.muted)
            }
        },
    )
}
