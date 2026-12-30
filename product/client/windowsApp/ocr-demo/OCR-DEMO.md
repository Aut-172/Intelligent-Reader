# Windows local OCR demo

This uses only a generated image-only PDF and a new local SQLite database. It never submits content to a network service. Install nothing if a trusted local Tesseract and `eng.traineddata` are already available. The script refuses to overwrite an existing work directory.

From PowerShell, with a Windows app package containing `app/windowsApp.jar` (or another app directory with all runtime JARs), run:

```powershell
& 'D:\Develop\Project\Intelligent-Reader\product\client\windowsApp\ocr-demo\Invoke-OcrDemo.ps1' `
  -AppDirectory 'E:\IntelligentReader-packages\reader-windows-b11e2d04dc3e49259760caab7368db39\IntelligentReader\app' `
  -WorkDirectory 'E:\ocr-demo-run-1' `
  -Tesseract 'D:\Scoop\apps\tesseract\current\tesseract.exe' `
  -Tessdata 'D:\Scoop\persist\tesseract\tessdata' `
  -Java 'D:\java\jdk-21\bin\java.exe'
```

Supply paths appropriate to your installed package, executable and models. The script invokes the existing CLI `import`, `process`, `list`, and scoped `search`; it fails unless the generated scan becomes a `READY` document without degradation and the OCR-only word `ORCHID` is searchable. The document remains a raster image in the PDF; the extracted text is in the reader's local index, **not** an inserted PDF text layer. To inspect further, set `READER_LOCAL_DB` to the generated `reader.db` and use `reader.windows.ReaderCliKt read <document-id>` or `search ORCHID <document-id>` with the printed ID, same app classpath and OCR environment.

For the strict integration test, set `READER_OCR_INTEGRATION=true` and the three `READER_OCR_*` variables before running `:windowsApp:test --tests reader.windows.local.LocalOcrTest` in an isolated build workspace. Without that flag, the hardware-dependent test is skipped; with it, missing engine or model configuration fails.
