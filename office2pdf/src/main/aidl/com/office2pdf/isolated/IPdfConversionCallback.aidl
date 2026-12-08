/*
 * Copyright 2026 office2pdf contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.office2pdf.isolated;

import android.os.ParcelFileDescriptor;

oneway interface IPdfConversionCallback {
    void onPasswordRequired(String jobId, String url, int attempt);
    void onProgress(String jobId, String phase, int percent);
    void onSuccess(String jobId, int pageCount, long bytesWritten);
    void onFailure(String jobId, int code, String message);
}
