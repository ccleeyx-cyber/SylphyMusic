// Regenerates the GBK->Unicode table embedded in lib/services/text_encoding.dart.
//
// Windows only (uses code page 936 via PowerShell). Run from the repo root:
//   dart tool/gen_gbk_table.dart
//
// The table is emitted as sorted big-endian uint16 pairs (gbkCode, unicode),
// base64-encoded, and spliced between the _gbkTableBase64 markers.
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

void main() {
  const script = r'''
[System.Text.Encoding]::RegisterProvider([System.Text.CodePagesEncodingProvider]::Instance)
$gbk = [System.Text.Encoding]::GetEncoding(936)
$latin = [System.Text.Encoding]::GetEncoding(28591)
$pairs = New-Object System.Collections.Generic.List[byte]
for ($lead = 0x81; $lead -le 0xFE; $lead++) {
  $bytes = New-Object byte[] 406
  $trails = New-Object System.Collections.Generic.List[int]
  $i = 0
  foreach ($trail in 0x40..0xFE) {
    if ($trail -eq 0x7F) { continue }
    $bytes[$i++] = [byte]$lead
    $bytes[$i++] = [byte]$trail
    $trails.Add($trail)
  }
  $text = $gbk.GetString($bytes, 0, $i)
  $chars = $text.ToCharArray()
  for ($k = 0; $k -lt $chars.Length; $k++) {
    $u = [int]$chars[$k]
    if ($u -eq 0xFFFD -or $u -eq 0x3F) { continue }
    # Verify round trip so ambiguous mappings stay out of the table.
    $one = $gbk.GetBytes([string]$chars[$k])
    if ($one.Length -ne 2 -or $one[0] -ne $lead -or $one[1] -ne $trails[$k]) { continue }
    $pairs.Add([byte]($lead)); $pairs.Add([byte]$trails[$k])
    $pairs.Add([byte]($u -shr 8)); $pairs.Add([byte]($u -band 0xFF))
  }
}
[Convert]::ToBase64String($pairs.ToArray())
''';
  final result = Process.runSync('pwsh', ['-NoProfile', '-Command', script]);
  if (result.exitCode != 0) {
    stderr.writeln(result.stderr);
    exit(1);
  }
  final b64 = (result.stdout as String).trim();
  final raw = base64.decode(b64);
  if (raw.length % 4 != 0 || raw.length < 40000) {
    stderr.writeln('unexpected table size: ${raw.length}');
    exit(1);
  }
  // Sanity: "你好" GBK C4E3 BAC3 must map to U+4F60 U+597D.
  final data = ByteData.sublistView(raw);
  final table = <int, int>{};
  for (var i = 0; i + 3 < raw.length; i += 4) {
    table[data.getUint16(i)] = data.getUint16(i + 2);
  }
  if (table[0xC4E3] != 0x4F60 || table[0xBAC3] != 0x597D) {
    stderr.writeln('sanity check failed');
    exit(1);
  }
  final file = File('lib/services/text_encoding.dart');
  var source = file.readAsStringSync();
  final pattern = RegExp(
    r"const _gbkTableBase64 =\s*'[^']*';",
    dotAll: true,
  );
  if (!pattern.hasMatch(source)) {
    // First run after a rewrite: append the constant at the end of the file.
    source =
        '${source.trimRight()}\n\nconst _gbkTableBase64 =\n    \'$b64\';\n';
  } else {
    source =
        source.replaceFirst(pattern, "const _gbkTableBase64 =\n    '$b64';");
  }
  file.writeAsStringSync(source);
  stdout.writeln('embedded ${raw.length ~/ 4} GBK mappings');
}
