# Copyright 2026 office2pdf contributors
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0

# Entry points referenced from the manifest.
-keep class com.office2pdf.lite.MainActivity { *; }
-keep class com.office2pdf.lite.PdfViewerActivity { *; }

# The SDK ships its own consumer rules (public API, JNI natives, worker service);
# this file only covers the app's own components.
