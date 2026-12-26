# VideoStego Integration Report

The current source integration and verification boundary are documented in [`整阶段整合与验证报告.md`](整阶段整合与验证报告.md).

- Base: the user-uploaded `VideoStego_隐藏队列与后台任务修复源码.zip`.
- New ZIP/APK, MP4, VST and PDF hide jobs route through SGCM0004. The PDFBox attachment API requires one readable temporary attachment file, but no SGCM0002 ZIP bundle or SGCM0003 archive is created for new jobs. Old SGCM0002/SGCM0003 extraction compatibility remains.
- Carrier IO and Argon2id derivation overlap; MP4 box lengths are precomputed; ZIP/APK and VST are streamed to STORED entries; PDF uses an SGCM0004 attachment payload; output staging is validated before publication.
- Multi-carrier/multi-payload tasks map one-to-one when counts match, with the established single-carrier/multiple-payload and single-payload/multiple-carrier modes retained.
- File manager batch selection, per-item success/failure reconciliation and storage authorization restoration remain integrated.
- Independent JVM/adapter checks are listed in the Chinese report. Full Gradle/JUnit/Android build and Android 14 device tests could not run because Gradle 9.6.1 could not be downloaded (`services.gradle.org` DNS failure) and no Android SDK/adb is available.

No APK is included because no Android build was produced in this environment.
