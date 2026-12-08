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

import com.office2pdf.isolated.ConversionRequest;
import com.office2pdf.isolated.IPdfConversionCallback;

interface IOfficeConversion {
    void convert(in ConversionRequest request, in IPdfConversionCallback callback);
    void providePassword(String jobId, in String password);
    void cancel(String jobId);
    void ping();
}
