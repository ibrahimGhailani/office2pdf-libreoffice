#!/usr/bin/env python3
"""
Apply idempotent, upstream-verified minimal build patches to LibreOffice 26.2.7.3.

Patches:
  1. solenv/gbuild/platform/ANDROID_AARCH64_GCC.mk (-Oz, -g0, hidden visibility, sections)
  2. configure.ac (memory-safe ThinLTO -flto=thin -Oz when --lto on)
  3. android/Bootstrap/Makefile.shared (lld, --gc-sections, --icf=all,
     --pack-dyn-relocs=android, 16 KB page alignment, --strip-all, optional NSS removal)
  4. android/Bootstrap/version.map (export only LOK + redirect_stdio + RTTI)
  5. external/icu/ExternalProject_icu.mk (invoke filter-icu-data.py before data build)
  6. android/source/Makefile & solenv/bin/native-code.py (phase1 or phase2 pruning)
"""

import argparse
import os
import re
import sys
from pathlib import Path
from typing import Callable

MARKER = "# office2pdf-minimal"


def read_text(path: Path) -> str:
    if not path.is_file():
        raise FileNotFoundError(f"Expected upstream file not found: {path}")
    return path.read_text(encoding="utf-8")


def write_text(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8")


def apply_patch(
    path: Path,
    tag: str,
    transform: Callable[[str], str],
) -> str:
    """
    Apply a transform to `path` idempotently.

    If `tag` is already in the file, returns 'unchanged (idempotent)'.
    Otherwise runs `transform(original)` (which must assert expected upstream
    anchors exist and inject `tag`), writes the file, and returns 'patched'.
    """
    original = read_text(path)
    if tag in original:
        return "unchanged (already patched)"
    updated = transform(original)
    if tag not in updated:
        raise AssertionError(f"Transform for {path} forgot to inject marker {tag!r}")
    write_text(path, updated)
    return "patched"


def patch_android_aarch64_mk(src: Path) -> str:
    path = src / "solenv/gbuild/platform/ANDROID_AARCH64_GCC.mk"
    tag = f"{MARKER}: ANDROID_AARCH64_GCC"

    def _tx(text: str) -> str:
        anchor = "gb_COMPILEROPTFLAGS := -Os"
        if anchor not in text:
            raise AssertionError(f"{path}: expected anchor {anchor!r} not found")
        end_anchor = "include $(GBUILDDIR)/platform/android.mk"
        if end_anchor not in text:
            raise AssertionError(f"{path}: expected anchor {end_anchor!r} not found")

        text = text.replace(
            anchor,
            f"{tag}\ngb_COMPILEROPTFLAGS := -Oz",
            1,
        )
        text = text.replace(
            end_anchor,
            (
                f"{end_anchor}\n\n"
                "gb_DEBUGINFO_FLAGS := -g0\n"
                "gb_LinkTarget_CFLAGS += -ffunction-sections -fdata-sections -fvisibility=hidden -g0\n"
                "gb_LinkTarget_CXXFLAGS += -ffunction-sections -fdata-sections -fvisibility=hidden -fvisibility-inlines-hidden -g0"
            ),
            1,
        )
        return text

    return apply_patch(path, tag, _tx)


def patch_configure_ac(src: Path, lto: str) -> str:
    path = src / "configure.ac"
    tag = f"{MARKER}: configure-lto-{lto}"
    # Clean any opposite lto marker first if re-invoked with a different --lto value.
    other_tag = f"{MARKER}: configure-lto-{'off' if lto == 'on' else 'on'}"
    original = read_text(path)
    if tag in original:
        return "unchanged (already patched)"

    thin_line = f'        {tag}\n        ANDROIDCFLAGS="$ANDROIDCFLAGS -flto=thin -Oz"'
    orig_line = '        ANDROIDCFLAGS="$ANDROIDCFLAGS -flto -fuse-linker-plugin -O2"'

    if other_tag in original:
        if lto == "on":
            updated = original.replace(other_tag, tag).replace(orig_line, '        ANDROIDCFLAGS="$ANDROIDCFLAGS -flto=thin -Oz"')
        else:
            updated = original.replace(
                f'        {other_tag}\n        ANDROIDCFLAGS="$ANDROIDCFLAGS -flto=thin -Oz"',
                f"        {tag}\n{orig_line}",
            )
        write_text(path, updated)
        return "reconfigured"

    if lto == "off":
        if orig_line not in original:
            raise AssertionError(f"{path}: expected LTO line not found")
        updated = original.replace(orig_line, f"        {tag}\n{orig_line}", 1)
        write_text(path, updated)
        return "patched (lto=off)"

    if orig_line not in original:
        raise AssertionError(f"{path}: expected LTO line {orig_line!r} not found")
    updated = original.replace(orig_line, thin_line, 1)
    write_text(path, updated)
    return "patched (lto=on, ThinLTO -Oz)"


def patch_makefile_shared(src: Path, crypto: str, lto: str) -> str:
    path = src / "android/Bootstrap/Makefile.shared"
    tag = f"{MARKER}: Makefile.shared crypto={crypto} lto={lto}"
    original = read_text(path)
    if tag in original:
        return "unchanged (already patched)"

    # Strip any prior office2pdf-minimal header/edits if re-running with different flags
    if MARKER in original:
        raise AssertionError(
            f"{path}: already patched with different options; run against a clean source tree"
        )

    nss_block_re = re.compile(
        r"NSSLIBS\s*=\s*freebl3\s*\\(?:\n\s+\S+\s*\\)*\n\s+ssl3\s*\\?\n",
        re.MULTILINE,
    )
    if not nss_block_re.search(original):
        raise AssertionError(f"{path}: expected NSSLIBS block not found")

    link_anchor = "$(CXX) -Wl,--build-id=sha1 -Wl,--gc-sections -Wl,--version-script=../Bootstrap/version.map"
    if link_anchor not in original:
        raise AssertionError(f"{path}: expected link command anchor not found")

    nss_target_old = (
        "$(SODEST)/nss-libraries :\n"
        "\tmkdir -p $(SODEST)\n"
        "\t$(foreach lib,$(NSSLIBS),$(STRIP) -o $(SODEST)/lib$(lib).so $(INSTDIR)/$(LIBO_LIB_FOLDER)/lib$(lib).so;)"
    )
    if nss_target_old not in original:
        raise AssertionError(f"{path}: expected nss-libraries target not found")

    extra_ld = (
        "-fuse-ld=lld -Wl,--gc-sections -Wl,--icf=all "
        "-Wl,--pack-dyn-relocs=android "
        "-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 "
        "-Wl,-u,JNI_OnLoad -Wl,-u,libreofficekit_set_javavm "
        "-Wl,-u,libreofficekit_initialize -Wl,-u,libreofficekit_hook "
        "-Wl,-u,libreofficekit_hook_2 "
        "-Wl,-u,Java_org_libreoffice_android_Bootstrap_redirect_1stdio "
        "-Wl,--strip-all"
    )
    if lto == "on":
        extra_ld += " -Wl,--lto-O2"

    updated = f"{tag}\n" + original.replace(
        link_anchor,
        f"$(CXX) {extra_ld} -Wl,--build-id=sha1 -Wl,--version-script=../Bootstrap/version.map",
        1,
    )

    if crypto == "openssl":
        updated = nss_block_re.sub("NSSLIBS =\n", updated, count=1)
        updated = updated.replace(
            nss_target_old,
            (
                "$(SODEST)/nss-libraries :\n"
                "\tmkdir -p $(SODEST)\n"
                "\t$(if $(NSSLIBS),$(foreach lib,$(NSSLIBS),$(STRIP) -o $(SODEST)/lib$(lib).so $(INSTDIR)/$(LIBO_LIB_FOLDER)/lib$(lib).so;))"
            ),
            1,
        )

    write_text(path, updated)
    return f"patched (crypto={crypto}, lto={lto})"


def patch_version_map(src: Path) -> str:
    path = src / "android/Bootstrap/version.map"
    tag = f"/* {MARKER}: version.map */"

    def _tx(text: str) -> str:
        if "libreofficekit_*;" not in text or "local:" not in text:
            raise AssertionError(f"{path}: unexpected version.map structure")
        return (
            f"{tag}\n"
            "dummy {\n"
            "     global:\n"
            "        JNI_OnLoad;\n"
            "        libreofficekit_initialize;\n"
            "        libreofficekit_set_javavm;\n"
            "        libreofficekit_hook;\n"
            "        libreofficekit_hook_2;\n"
            "        Java_org_libreoffice_android_Bootstrap_redirect_1stdio;\n"
            "        _ZTI*; _ZTS*; # weak RTTI symbols for C++ exceptions\n"
            "    local:\n"
            "        *;\n"
            "};\n"
        )

    return apply_patch(path, tag, _tx)


def patch_external_icu_mk(
    src: Path,
    filter_script: str,
    locales: str,
    keep_cjk_brkitr: bool,
) -> str:
    path = src / "external/icu/ExternalProject_icu.mk"
    cjk_flag = " --keep-cjk-brkitr" if keep_cjk_brkitr else ""
    tag = f"{MARKER}: ExternalProject_icu locales={locales} keep_cjk={keep_cjk_brkitr}"

    original = read_text(path)
    if tag in original:
        return "unchanged (already patched)"
    if MARKER in original:
        raise AssertionError(
            f"{path}: already patched with different ICU settings; run against a clean source tree"
        )

    # Target the Unix/Android (non-WNT) branch right after AR="$(AR)" RANLIB="$(RANLIB)"
    anchor = (
        '\t\t\tAR="$(AR)" RANLIB="$(RANLIB)" \\\n'
        '\t\t&& $(MAKE) $(if $(CROSS_COMPILING),DATASUBDIR=data) $(if $(verbose),VERBOSE=1) \\'
    )
    if anchor not in original:
        raise AssertionError(f"{path}: expected Unix/Android $(MAKE) DATASUBDIR=data anchor not found")
    if original.count(anchor) != 1:
        raise AssertionError(f"{path}: expected exactly 1 Unix/Android anchor, found {original.count(anchor)}")

    # Note: no commas inside GNU Make $(if ...) body; shell uses $$ for variables.
    icu_filter_cmd = (
        '\t\t\tAR="$(AR)" RANLIB="$(RANLIB)" \\\n'
        f"\t\t&& $(if $(CROSS_COMPILING),"
        f"for icudat in data/in/icudt*l.dat; do "
        f'[ -f "$$icudat" ] && '
        f'LD_LIBRARY_PATH="$(WORKDIR_FOR_BUILD)/UnpackedTarball/icu/source/lib:$$LD_LIBRARY_PATH" '
        f'python3 "{filter_script}" '
        f'--icupkg "$(WORKDIR_FOR_BUILD)/UnpackedTarball/icu/source/bin/icupkg" '
        f'--dat "$$icudat" '
        f'--locales "{locales}"{cjk_flag}; '
        f"done &&) $(MAKE) $(if $(CROSS_COMPILING),DATASUBDIR=data) $(if $(verbose),VERBOSE=1) \\"
    )

    updated = f"{tag}\n" + original.replace(anchor, icu_filter_cmd, 1)
    write_text(path, updated)
    return "patched"


def patch_lo_all_static_libs(src: Path, crypto: str) -> str:
    """
    Ensure bin/lo-all-static-libs includes libxmlsec1-openssl.a when built with
    OpenSSL and emits only existing .a/.o files (preventing Make 'No rule to
    make target' errors for disabled externals like libxmlsec1-nss.a or coinmp).
    """
    path = src / "bin/lo-all-static-libs"
    tag = f"{MARKER}: lo-all-static-libs crypto={crypto}"
    original = read_text(path)
    if tag in original:
        return "unchanged (already patched)"
    if MARKER in original:
        raise AssertionError(
            f"{path}: already patched with different options; run against a clean source tree"
        )

    xmlsec_anchor = '    oslibs="$oslibs $WORKDIR/UnpackedTarball/xmlsec/src/nss/.libs/libxmlsec1-nss.a"'
    if xmlsec_anchor not in original:
        raise AssertionError(f"{path}: expected xmlsec nss line not found")

    echo_anchor = "echo $INSTDIR/$LIBO_LIB_FOLDER/lib*.a \\"
    if echo_anchor not in original:
        raise AssertionError(f"{path}: expected final echo anchor not found")

    if crypto == "openssl":
        xmlsec_replacement = (
            '    oslibs="$oslibs $WORKDIR/UnpackedTarball/xmlsec/src/openssl/.libs/libxmlsec1-openssl.a"'
        )
    else:
        xmlsec_replacement = xmlsec_anchor

    updated = original.replace(xmlsec_anchor, f"    {tag}\n{xmlsec_replacement}", 1)

    idx = updated.index(echo_anchor)
    prefix = updated[:idx]
    echo_block = updated[idx:].strip()
    # Replace leading `echo ` with a POSIX loop that only prints existing files
    # so unexpanded globs and disabled optional archives never break Make prereqs.
    lib_expr = echo_block[len("echo "):]
    filtered_block = (
        "_office2pdf_out=''\n"
        f"for _f in {lib_expr}; do\n"
        '    test -f "$_f" && _office2pdf_out="$_office2pdf_out $_f"\n'
        "done\n"
        'echo $_office2pdf_out\n'
    )
    updated = prefix + filtered_block
    write_text(path, updated)
    return f"patched (crypto={crypto}, existing-files filter)"


HEADLESS_MSOFFICE_GROUP_DEF = """# office2pdf-minimal: headless_msoffice
headless_msoffice_factory_list = [
    ("libi18npoollo.a", "i18npool_component_getFactory"),
    ("libsvtlo.a", "svt_component_getFactory"),
    ]

headless_msoffice_constructor_list = [
# animations/source/animcore/animcore.component
    "com_sun_star_animations_AnimateColor_get_implementation",
    "com_sun_star_animations_AnimateMotion_get_implementation",
    "com_sun_star_animations_AnimatePhysics_get_implementation",
    "com_sun_star_animations_AnimateSet_get_implementation",
    "com_sun_star_animations_AnimateTransform_get_implementation",
    "com_sun_star_animations_Animate_get_implementation",
    "com_sun_star_animations_Command_get_implementation",
    "com_sun_star_animations_IterateContainer_get_implementation",
    "com_sun_star_animations_ParallelTimeContainer_get_implementation",
    "com_sun_star_animations_SequenceTimeContainer_get_implementation",
    "com_sun_star_animations_TransitionFilter_get_implementation",
# UnoControls/util/ctl.component
    "stardiv_UnoControls_FrameControl_get_implementation",
    "stardiv_UnoControls_ProgressBar_get_implementation",
    "stardiv_UnoControls_ProgressMonitor_get_implementation",
    "stardiv_UnoControls_StatusIndicator_get_implementation",
# canvas/source/factory/canvasfactory.component
    "com_sun_star_comp_rendering_CanvasFactory_get_implementation",
# canvas/source/vcl/vclcanvas.component
    "com_sun_star_comp_rendering_Canvas_VCL_get_implementation",
    "com_sun_star_comp_rendering_SpriteCanvas_VCL_get_implementation",
# chart2/source/chart2.component (model/view/types only; UI controllers/dialogs dropped)
    "com_sun_star_chart2_ExponentialScaling_get_implementation",
    "com_sun_star_chart2_LinearScaling_get_implementation",
    "com_sun_star_chart2_LogarithmicScaling_get_implementation",
    "com_sun_star_chart2_PowerScaling_get_implementation",
    "com_sun_star_comp_chart_AreaChartType_get_implementation",
    "com_sun_star_comp_chart_BarChartType_get_implementation",
    "com_sun_star_comp_chart_BubbleChartType_get_implementation",
    "com_sun_star_comp_chart_CachedDataSequence_get_implementation",
    "com_sun_star_comp_chart_CandleStickChartType_get_implementation",
    "com_sun_star_comp_chart_ChartTypeManager_get_implementation",
    "com_sun_star_comp_chart_ColumnChartType_get_implementation",
    "com_sun_star_comp_chart_DataSeries_get_implementation",
    "com_sun_star_comp_chart_DataSource_get_implementation",
    "com_sun_star_comp_chart_FilledNetChartType_get_implementation",
    "com_sun_star_comp_chart_FormattedString_get_implementation",
    "com_sun_star_comp_chart_InternalDataProvider_get_implementation",
    "com_sun_star_comp_chart_LineChartType_get_implementation",
    "com_sun_star_comp_chart_NetChartType_get_implementation",
    "com_sun_star_comp_chart_PieChartType_get_implementation",
    "com_sun_star_comp_chart_ScatterChartType_get_implementation",
    "com_sun_star_comp_chart2_Axis_get_implementation",
    "com_sun_star_comp_chart2_CartesianCoordinateSystem2d_get_implementation",
    "com_sun_star_comp_chart2_CartesianCoordinateSystem3d_get_implementation",
    "com_sun_star_comp_chart2_ChartModel_get_implementation",
    "com_sun_star_comp_chart2_ChartView_get_implementation",
    "com_sun_star_comp_chart2_ConfigDefaultColorScheme_get_implementation",
    "com_sun_star_comp_chart2_Diagram_get_implementation",
    "com_sun_star_comp_chart2_ErrorBar_get_implementation",
    "com_sun_star_comp_chart2_ExponentialRegressionCurve_get_implementation",
    "com_sun_star_comp_chart2_GridProperties_get_implementation",
    "com_sun_star_comp_chart2_LabeledDataSequence_get_implementation",
    "com_sun_star_comp_chart2_Legend_get_implementation",
    "com_sun_star_comp_chart2_LinearRegressionCurve_get_implementation",
    "com_sun_star_comp_chart2_LogarithmicRegressionCurve_get_implementation",
    "com_sun_star_comp_chart2_MeanValueRegressionCurve_get_implementation",
    "com_sun_star_comp_chart2_MovingAverageRegressionCurve_get_implementation",
    "com_sun_star_comp_chart2_PageBackground_get_implementation",
    "com_sun_star_comp_chart2_PolarCoordinateSystem2d_get_implementation",
    "com_sun_star_comp_chart2_PolarCoordinateSystem3d_get_implementation",
    "com_sun_star_comp_chart2_PolynomialRegressionCurve_get_implementation",
    "com_sun_star_comp_chart2_PotentialRegressionCurve_get_implementation",
    "com_sun_star_comp_chart2_RegressionEquation_get_implementation",
    "com_sun_star_comp_chart2_Title_get_implementation",
    "com_sun_star_comp_chart2_XMLFilter_get_implementation",
    "com_sun_star_comp_chart2_ChartDocumentWrapper_get_implementation",
# comphelper/util/comphelp.component
    "com_sun_star_comp_MemoryStream",
    "com_sun_star_comp_task_OfficeRestartManager",
    "AnyCompareFactory_get_implementation",
    "IndexedPropertyValuesContainer_get_implementation",
    "NamedPropertyValuesContainer_get_implementation",
    "com_sun_star_comp_comphelper_OPropertyBag",
    "com_sun_star_comp_SequenceInputStreamService",
    "com_sun_star_comp_SequenceOutputStreamService",
    "com_sun_star_comp_util_OfficeInstallationDirectories",
    "org_openoffice_comp_comphelper_EnumerableMap",
# configmgr/source/configmgr.component
    "com_sun_star_comp_configuration_ConfigurationProvider_get_implementation",
    "com_sun_star_comp_configuration_ConfigurationRegistry_get_implementation",
    "com_sun_star_comp_configuration_DefaultProvider_get_implementation",
    "com_sun_star_comp_configuration_ReadOnlyAccess_get_implementation",
    "com_sun_star_comp_configuration_ReadWriteAccess_get_implementation",
    "com_sun_star_comp_configuration_Update_get_implementation",
# cppcanvas/source/uno/mtfrenderer.component
    "com_sun_star_comp_rendering_MtfRenderer_get_implementation",
# drawinglayer/drawinglayer.component
    "drawinglayer_XPrimitive2DRenderer",
# embeddedobj/util/embobj.component & emboleobj.windows.component
    "embeddedobj_UNOEmbeddedObjectCreator_get_implementation",
    "embeddedobj_OOoEmbeddedObjectFactory_get_implementation",
    "embeddedobj_OOoSpecialEmbeddedObjectFactory_get_implementation",
    "embeddedobj_OleEmbeddedObjectFactory_get_implementation",
# emfio/emfio.component
    "emfio_emfreader_XEmfParser_get_implementation",
# eventattacher/source/evtatt.component
    "eventattacher_EventAttacher",
# filter/source/config/cache/filterconfig1.component
    "filter_ConfigFlush_get_implementation",
    "filter_TypeDetection_get_implementation",
    "filter_FrameLoaderFactory_get_implementation",
    "filter_FilterFactory_get_implementation",
    "filter_ContentHandlerFactory_get_implementation",
# filter/source/pdf/pdffilter.component
    "filter_PdfDecomposer_get_implementation",
    "filter_PDFExportInteractionHandler_get_implementation",
    "filter_PDFFilter_get_implementation",
    "filter_PDFDialog_get_implementation",
# filter/source/xmlfilterdetect/xmlfd.component & xmlfa & storagefd
    "filter_XMLFilterDetect_get_implementation",
    "filter_XmlFilterAdaptor_get_implementation",
    "filter_StorageFilterDetect_get_implementation",
# framework/util/fwk.component (core frame/loader/config, no popup/toolbar controllers)
    "com_sun_star_comp_framework_AutoRecovery_get_implementation",
    "com_sun_star_comp_framework_Desktop_get_implementation",
    "com_sun_star_comp_framework_Frame_get_implementation",
    "com_sun_star_comp_framework_JobExecutor_get_implementation",
    "com_sun_star_comp_framework_jobs_JobDispatch_get_implementation",
    "com_sun_star_comp_framework_LayoutManager_get_implementation",
    "com_sun_star_comp_framework_ModuleManager_get_implementation",
    "com_sun_star_comp_framework_ModuleUIConfigurationManager_get_implementation",
    "com_sun_star_comp_framework_ModuleUIConfigurationManagerSupplier_get_implementation",
    "com_sun_star_comp_framework_PathSettings_get_implementation",
    "com_sun_star_comp_framework_PathSubstitution_get_implementation",
    "com_sun_star_comp_framework_StatusIndicatorFactory_get_implementation",
    "com_sun_star_comp_framework_TaskCreator_get_implementation",
    "com_sun_star_comp_framework_UIConfigurationManager_get_implementation",
    "com_sun_star_comp_framework_UIElementFactoryManager_get_implementation",
    "com_sun_star_comp_framework_URLTransformer_get_implementation",
    "com_sun_star_comp_framework_WindowStateConfiguration_get_implementation",
    "org_apache_openoffice_comp_framework_ContextChangeEventMultiplexer_get_implementation",
# i18npool/util/i18npool.component & i18nsearch
    "com_sun_star_i18n_BreakIterator_get_implementation",
    "com_sun_star_i18n_BreakIterator_Unicode_get_implementation",
    "com_sun_star_i18n_CharacterClassification_get_implementation",
    "com_sun_star_i18n_CharacterClassification_Unicode_get_implementation",
    "com_sun_star_i18n_Collator_get_implementation",
    "com_sun_star_i18n_LocaleDataImpl_get_implementation",
    "com_sun_star_i18n_NativeNumberSupplier_get_implementation",
    "com_sun_star_i18n_NumberFormatCodeMapper_get_implementation",
    "com_sun_star_i18n_Transliteration_get_implementation",
    "com_sun_star_i18n_Transliteration_IGNORE_CASE_get_implementation",
    "com_sun_star_i18n_Transliteration_IGNORE_KANA_get_implementation",
    "com_sun_star_i18n_Transliteration_IGNORE_WIDTH_get_implementation",
    "com_sun_star_text_DefaultNumberingProvider_get_implementation",
    ("i18npool_BreakIterator_ja_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ja"),
    ("i18npool_BreakIterator_ko_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ko"),
    ("i18npool_BreakIterator_zh_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_zh"),
    ("i18npool_BreakIterator_zh_TW_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_zh"),
    "i18npool_CalendarImpl_get_implementation",
    "i18npool_Calendar_ROC_get_implementation",
    "i18npool_Calendar_dangi_get_implementation",
    "i18npool_Calendar_buddhist_get_implementation",
    "i18npool_Calendar_gengou_get_implementation",
    "i18npool_Calendar_gregorian_get_implementation",
    "i18npool_Calendar_hanja_get_implementation",
    "i18npool_Calendar_hanja_yoil_get_implementation",
    "i18npool_Calendar_hijri_get_implementation",
    "i18npool_Calendar_jewish_get_implementation",
    "i18npool_ChapterCollator_get_implementation",
    "i18npool_Collator_Unicode_get_implementation",
    "i18npool_IndexEntrySupplier_get_implementation",
    "i18npool_IndexEntrySupplier_Unicode_get_implementation",
    "i18npool_IndexEntrySupplier_asian_get_implementation",
    ("i18npool_IndexEntrySupplier_ja_phonetic_alphanumeric_first_by_syllable_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ja"),
    ("i18npool_IndexEntrySupplier_ja_phonetic_alphanumeric_first_by_consonant_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ja"),
    ("i18npool_IndexEntrySupplier_ja_phonetic_alphanumeric_last_by_syllable_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ja"),
    ("i18npool_IndexEntrySupplier_ja_phonetic_alphanumeric_last_by_consonant_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ja"),
    ("i18npool_InputSequenceChecker_hi_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_hi"),
    ("i18npool_InputSequenceChecker_th_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_th"),
    ("i18npool_TextConversion_ko_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ko"),
    ("i18npool_TextConversion_zh_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_zh"),
    "i18npool_CharToNumEastIndic_ar_get_implementation",
    ("i18npool_CharToNumFullwidth_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ja"),
    ("i18npool_CharToNumHangul_ko_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ko"),
    "i18npool_CharToNumIndic_ar_get_implementation",
    ("i18npool_CharToNumIndic_hi_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_hi"),
    ("i18npool_CharToNumKanjiShort_ja_JP_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ja"),
    ("i18npool_CharToNumKanjiTraditional_ja_JP_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ja"),
    ("i18npool_CharToNumLower_ko_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ko"),
    ("i18npool_CharToNumUpper_ko_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_ko"),
    ("i18npool_CharToNum_th_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_th"),
    ("i18npool_NumToTextFullwidth_zh_CN_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_zh"),
    ("i18npool_NumToTextFullwidth_zh_TW_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_zh"),
    ("i18npool_NumToTextLower_zh_CN_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_zh"),
    ("i18npool_NumToTextLower_zh_TW_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_zh"),
    ("i18npool_NumToTextUpper_zh_CN_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_zh"),
    ("i18npool_NumToTextUpper_zh_TW_get_implementation", "#if WITH_LOCALE_ALL || WITH_LOCALE_zh"),
    "i18npool_TextSearch_get_implementation",
# io/source/io.component
    "io_Pump_get_implementation",
    "io_ODataInputStream_get_implementation",
    "io_ODataOutputStream_get_implementation",
    "io_OMarkableInputStream_get_implementation",
    "io_OMarkableOutputStream_get_implementation",
    "io_OObjectInputStream_get_implementation",
    "io_OObjectOutputStream_get_implementation",
    "io_OPipeImpl_get_implementation",
    "io_OAcceptor_get_implementation",
    "io_OConnector_get_implementation",
    "io_OTextInputStream_get_implementation",
    "io_OTextOutputStream_get_implementation",
# package/source/xstor/xstor.component & package/util/package2.component
    "package_OStorageFactory_get_implementation",
    "package_OZipFileAccess_get_implementation",
    "package_ZipPackage_get_implementation",
    "package_ManifestReader_get_implementation",
    "package_ManifestWriter_get_implementation",
# sax/source/expatwrap/expwrap.component
    "com_sun_star_comp_extensions_xml_sax_FastParser_get_implementation",
    "com_sun_star_comp_extensions_xml_sax_ParserExpat_get_implementation",
    "com_sun_star_extensions_xml_sax_Writer_get_implementation",
# sfx2/util/sfx.component
    "SfxDocumentMetaData_get_implementation",
    "com_sun_star_comp_office_FrameLoader_get_implementation",
    "com_sun_star_comp_sfx2_AppDispatchProvider_get_implementation",
    "com_sun_star_comp_sfx2_DocumentTemplates_get_implementation",
    "com_sun_star_comp_sfx2_GlobalEventBroadcaster_get_implementation",
# shell/source/backends/localebe/localebe1.component
    "shell_LocaleBackend_get_implementation",
# sot/util/sot.component
    "com_sun_star_comp_embed_OLESimpleStorage",
# stoc/*
    "com_sun_star_comp_stoc_Introspection_get_implementation",
    "stoc_invocation_adapter_get_implementation",
    "com_sun_star_comp_stoc_CoreReflection_get_implementation",
    "stoc_FactoryImpl_get_implementation",
    "com_sun_star_comp_stoc_OServiceManagerWrapper_get_implementation",
    "com_sun_star_comp_stoc_TypeConverter_get_implementation",
    "com_sun_star_comp_uri_ExternalUriReferenceTranslator_get_implementation",
    "com_sun_star_comp_uri_UriReferenceFactory_get_implementation",
    "com_sun_star_comp_uri_UriSchemeParser_vndDOTsunDOTstarDOTexpand_get_implementation",
    "com_sun_star_comp_uri_UriSchemeParser_vndDOTsunDOTstarDOTscript_get_implementation",
# starmath/util/sm.component (embedded OMML/MathType equations)
    "Math_FormulaDocument_get_implementation",
    "Math_XMLContentExporter_get_implementation",
    "Math_XMLExporter_get_implementation",
    "Math_XMLImporter_get_implementation",
    "Math_XMLMetaExporter_get_implementation",
    "Math_XMLOasisMetaExporter_get_implementation",
    "Math_XMLOasisMetaImporter_get_implementation",
    "Math_XMLOasisSettingsExporter_get_implementation",
    "Math_XMLOasisSettingsImporter_get_implementation",
    "Math_XMLSettingsExporter_get_implementation",
    "com_sun_star_comp_Math_MathTypeFilter_get_implementation",
# svl/source/fsstor/fsstorage.component & svl/util/svl.component
    "svl_FSStorageFactory_get_implementation",
    "com_sun_star_uno_util_numbers_SvNumberFormatsSupplierServiceObject_get_implementation",
    "com_sun_star_uno_util_numbers_SvNumberFormatterServiceObject_get_implementation",
# vcl/vcl.android.component
    "com_sun_star_graphic_GraphicObject_get_implementation",
    "com_sun_star_comp_graphic_GraphicMapper_get_implementation",
    "com_sun_star_comp_graphic_GraphicProvider_get_implementation",
    "com_sun_star_frame_VCLSessionManagerClient_get_implementation",
    "vcl_FontIdentificator_get_implementation",
    "dtrans_CMimeContentTypeFactory_get_implementation",
    "vcl_SystemClipboard_get_implementation",
# svgio/svgio.component
    "svgio_XSvgParser_get_implementation",
# svx/util/svx.component & svxcore.component (core shapes/graphics only)
    "com_sun_star_drawing_SvxShapeCollection_get_implementation",
    "com_sun_star_comp_graphic_PrimitiveFactory2D_get_implementation",
    "com_sun_star_comp_Draw_GraphicExporter_get_implementation",
    "com_sun_star_drawing_EnhancedCustomShapeEngine_get_implementation",
# toolkit/util/tk.component (core VCLXToolkit + container/hatch only)
    "com_sun_star_comp_embed_HatchWindowFactory_get_implementation",
    "stardiv_Toolkit_VCLXPointer_get_implementation",
    "stardiv_Toolkit_VCLXPopupMenu_get_implementation",
    "stardiv_Toolkit_VCLXToolkit_get_implementation",
# ucb/*
    "ucb_UcbCommandEnvironment_get_implementation",
    "ucb_UcbContentProviderProxyFactory_get_implementation",
    "ucb_UcbPropertiesManager_get_implementation",
    "ucb_UcbStore_get_implementation",
    "ucb_UniversalContentBroker_get_implementation",
    "ucb_OFileAccess_get_implementation",
    "ucb_file_FileProvider_get_implementation",
    ("ucb_expand_ExpandContentProviderImpl_get_implementation", "#ifdef ANDROID"),
    "ucb_SortedDynamicResultSetFactory_get_implementation",
    "ucb_tdoc_ContentProvider_get_implementation",
    "ucb_tdoc_DocumentContentFactory_get_implementation",
    "ucb_HierarchyContentProvider_get_implementation",
    "ucb_HierarchyDataSource_get_implementation",
    "ucb_package_ContentProvider_get_implementation",
# unotools/util/utl.component
    "unotools_ServiceDocument_get_implementation",
    "unotools_OTempFileService_get_implementation",
# unoxml/source/service/unoxml.component
    "unoxml_CXPathAPI_get_implementation",
    "unoxml_CSAXDocumentBuilder_get_implementation",
    "unoxml_CDocumentBuilder_get_implementation",
# xmloff/util/xo.component (chart2 + animations + graphic/meta helpers; no xof OOo 1.x)
    "XMLMetaExportComponent_get_implementation",
    "XMLMetaImportComponent_get_implementation",
    "XMLVersionListPersistence_get_implementation",
    "com_sun_star_comp_Impress_XMLOasisImporter_get_implementation",
    "com_sun_star_comp_Draw_XMLOasisImporter_get_implementation",
    "com_sun_star_comp_Xmloff_AnimationsImport",
    "com_sun_star_comp_Chart_XMLOasisImporter_get_implementation",
    "com_sun_star_comp_Chart_XMLOasisMetaImporter_get_implementation",
    "com_sun_star_comp_Chart_XMLOasisMetaExporter_get_implementation",
    "com_sun_star_comp_Chart_XMLOasisStylesExporter_get_implementation",
    "com_sun_star_comp_Chart_XMLOasisContentExporter_get_implementation",
    "com_sun_star_comp_Chart_XMLOasisStylesImporter_get_implementation",
    "com_sun_star_comp_Chart_XMLOasisContentImporter_get_implementation",
    "com_sun_star_comp_Chart_XMLOasisExporter_get_implementation",
    "com_sun_star_comp_Svx_GraphicExportHelper_get_implementation",
    "com_sun_star_comp_Svx_GraphicImportHelper_get_implementation",
# xmlscript/util/xmlscript.component
    "com_sun_star_comp_xml_input_SaxDocumentHandler_get_implementation",
# oox/util/oox.component
    "com_sun_star_comp_oox_core_FastTokenHandler_get_implementation",
    "com_sun_star_comp_oox_FormatDetector_get_implementation",
    "com_sun_star_comp_oox_docprop_DocumentPropertiesImporter_get_implementation",
    "com_sun_star_comp_oox_ppt_PowerPointImport_get_implementation",
    "com_sun_star_comp_oox_crypto_StrongEncryptionDataSpace_get_implementation",
# Writer (.docx / .doc)
    "Writer_SwTextDocument_get_implementation",
    "com_sun_star_util_comp_FinalThreadManager_get_implementation",
    "com_sun_star_comp_writer_FormatDetector_get_implementation",
    "com_sun_star_comp_Writer_WriterFilter_get_implementation",
# Calc (.xlsx / .xls)
    "Calc_SpreadsheetDocument_get_implementation",
    "Calc_ScSpreadsheetSettings_get_implementation",
    "com_sun_star_comp_calc_ExcelBiffFormatDetector_get_implementation",
    "com_sun_star_comp_calc_FormatDetector_get_implementation",
    "com_sun_star_comp_oox_xls_ExcelFilter_get_implementation",
    "com_sun_star_comp_oox_xls_FormulaParser_get_implementation",
    "scaddins_AnalysisAddIn_get_implementation",
    "scaddins_ScaDateAddIn_get_implementation",
    "scaddins_ScaPricingAddIn_get_implementation",
# Impress (.pptx / .ppt)
    "sd_DrawingDocument_get_implementation",
    "com_sun_star_comp_Draw_DrawingModule_get_implementation",
    "sd_PresentationDocument_get_implementation",
    "com_sun_star_comp_draw_FormatDetector_get_implementation",
    ]

"""


def patch_native_code_py(src: Path, profile: str) -> str:
    path = src / "solenv/bin/native-code.py"
    if profile == "phase1":
        return "skipped (phase1 uses upstream core/writer/calc/draw groups)"

    tag = f"{MARKER}: headless_msoffice"

    def _tx(text: str) -> str:
        fmap_anchor = "factory_map = {"
        cmap_anchor = "constructor_map = {"
        if fmap_anchor not in text or cmap_anchor not in text:
            raise AssertionError(f"{path}: expected factory_map / constructor_map anchors not found")

        text = text.replace(
            fmap_anchor,
            HEADLESS_MSOFFICE_GROUP_DEF + fmap_anchor + "\n    'headless_msoffice' : headless_msoffice_factory_list,",
            1,
        )
        text = text.replace(
            cmap_anchor,
            cmap_anchor + "\n    'headless_msoffice' : headless_msoffice_constructor_list,",
            1,
        )
        return text

    return apply_patch(path, tag, _tx)


def patch_android_makefile(src: Path, profile: str) -> str:
    # Upstream 26.2.7.3 uses android/source/Makefile; support android/app/Makefile if ever present.
    candidates = [src / "android/source/Makefile", src / "android/app/Makefile"]
    path = next((p for p in candidates if p.is_file()), None)
    if path is None:
        raise FileNotFoundError(
            f"Expected android/source/Makefile or android/app/Makefile under {src}"
        )

    tag = f"{MARKER}: android-makefile profile={profile}"
    original = read_text(path)
    if tag in original:
        return f"unchanged ({path.relative_to(src)})"

    cmd_line = "\t$< -j -g core -g writer -g calc -g draw -g edit > $@"
    p1_line = "\t$< -g core -g writer -g calc -g draw > $@"
    p2_line = "\t$< -g headless_msoffice > $@"
    desired = p1_line if profile == "phase1" else p2_line

    # Support switching cleanly between phase1 and phase2 if already patched.
    other_profile = "phase2" if profile == "phase1" else "phase1"
    other_tag = f"{MARKER}: android-makefile profile={other_profile}"
    if other_tag in original:
        other_line = p2_line if profile == "phase1" else p1_line
        updated = original.replace(other_tag, tag).replace(other_line, desired)
        write_text(path, updated)
        return f"switched profile ({path.relative_to(src)} -> {profile})"

    if cmd_line not in original:
        raise AssertionError(f"{path}: expected native-code.py invocation {cmd_line!r} not found")

    updated = original.replace(cmd_line, f"\t{tag}\n{desired}", 1)
    write_text(path, updated)
    return f"patched ({path.relative_to(src)}, {profile})"


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Apply idempotent minimal Android build patches to LibreOffice 26.2.7.3."
    )
    parser.add_argument("--src", required=True, help="Path to LibreOffice source root.")
    parser.add_argument(
        "--profile",
        required=True,
        choices=("phase1", "phase2"),
        help="phase1: -g core/writer/calc/draw; phase2: -g headless_msoffice.",
    )
    parser.add_argument(
        "--crypto",
        required=True,
        choices=("nss", "openssl"),
        help="nss: keep 12 NSS/NSPR/SQLite libs; openssl: strip NSSLIBS from Makefile.shared.",
    )
    parser.add_argument(
        "--lto",
        default="on",
        choices=("on", "off"),
        help="Enable ThinLTO (-flto=thin -Oz) in configure.ac & -Wl,--lto-O2 (default: on).",
    )
    parser.add_argument(
        "--locales",
        default="en de fr es pt it ru ar tr zh ja ko",
        help="Space-separated ICU locales passed to filter-icu-data.py.",
    )
    parser.add_argument(
        "--keep-cjk-brkitr",
        action="store_true",
        help="Pass --keep-cjk-brkitr to filter-icu-data.py.",
    )
    parser.add_argument(
        "--filter-script",
        default=str(Path(__file__).resolve().parent / "filter-icu-data.py"),
        help="Path to filter-icu-data.py inside the build environment.",
    )
    args = parser.parse_args()

    src = Path(args.src).resolve()
    if not src.is_dir():
        print(f"ERROR: source directory not found: {src}", file=sys.stderr)
        return 1

    steps = [
        ("ANDROID_AARCH64_GCC.mk", patch_android_aarch64_mk(src)),
        ("configure.ac", patch_configure_ac(src, args.lto)),
        ("Makefile.shared", patch_makefile_shared(src, args.crypto, args.lto)),
        ("bin/lo-all-static-libs", patch_lo_all_static_libs(src, args.crypto)),
        ("version.map", patch_version_map(src)),
        (
            "ExternalProject_icu.mk",
            patch_external_icu_mk(src, args.filter_script, args.locales, args.keep_cjk_brkitr),
        ),
        ("native-code.py", patch_native_code_py(src, args.profile)),
        ("android/source/Makefile", patch_android_makefile(src, args.profile)),
    ]

    for name, status in steps:
        print(f"[patch-lo-minimal] {name:24s}: {status}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
