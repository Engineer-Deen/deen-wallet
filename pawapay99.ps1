# DeenWallet Transfer - the paying number is found in the payment event wherever Monime puts it
#
# Run from the SERVER project root (the folder that contains pom.xml):
#     powershell -ExecutionPolicy Bypass -File .\pawapay99.ps1
#
# Run AFTER pawapay98.ps1. Server only: rebuild and restart. No migration.
# When a payment code is paid, the paying number is saved on the transaction (it was only read from one exact place in Monime's event).
# Now, if it is not there, the whole event is searched for a paying phone number. If none is found, one log line lists the field NAMES of the event
# (never the values), so the exact place can be seen and fixed. Numbers already missing on old transactions are not filled in (see the Monime dashboard).
# Everything is checked first; nothing is written unless it all fits. No backup files are created.
$ErrorActionPreference = 'Stop'
$utf8 = New-Object System.Text.UTF8Encoding($false)
$root = (Get-Location).Path
if (-not (Test-Path (Join-Path $root 'pom.xml'))) { throw 'Run this from the folder that contains pom.xml.' }
$mk = Join-Path $root 'src/main/java/com/glr/deenwallet/monime/WebhookController.java'
if (-not (Test-Path $mk)) { throw 'Run this from the folder that contains pom.xml. Nothing changed.' }
$mt = Get-Content -Raw -LiteralPath $mk
if ($mt.Contains('private static String[] findPayer')) { Write-Host 'Already applied - nothing to do.' -ForegroundColor Yellow; exit 0 }
if (-not $mt.Contains('Could not save the paying number')) { throw 'This project is not at the expected version (run the earlier pawapay patches first, in order). Nothing changed.' }
$files = @{}
function Load-File([string]$rel) {
  $p = Join-Path $root $rel
  if (-not (Test-Path $p)) { throw "$rel was not found. Nothing changed." }
  $raw = [System.IO.File]::ReadAllText($p, $utf8)
  $script:files[$rel] = @{ path = $p; crlf = $raw.Contains("`r`n"); text = $raw.Replace("`r`n", "`n") }
}
function Edit-Text([string]$rel, [string]$old, [string]$new, [string]$what) {
  $old = $old.Replace("`r`n", "`n").TrimEnd("`n"); $new = $new.Replace("`r`n", "`n").TrimEnd("`n")
  $f = $script:files[$rel]
  $i = $f.text.IndexOf($old, [StringComparison]::Ordinal)
  if ($i -lt 0) { throw "${rel}: the '$what' part was not found (the file differs from the expected version). Nothing changed." }
  if ($f.text.IndexOf($old, $i + 1, [StringComparison]::Ordinal) -ge 0) { throw "${rel}: the '$what' part was found twice. Nothing changed." }
  $f.text = $f.text.Substring(0, $i) + $new + $f.text.Substring($i + $old.Length)
}
$newFiles = @{}
function Add-New([string]$rel, [string]$text) {
  if (Test-Path (Join-Path $root $rel)) { throw "$rel already exists. Nothing changed." }
  $script:newFiles[$rel] = $text.Replace("`r`n", "`n").TrimEnd("`n") + "`n"
}

Load-File 'src\main\java\com\glr\deenwallet\monime\WebhookController.java'
$o1 = @'
    /** A paid payment code names the number that paid; it is saved on transfers made without a paying number. Best effort: never fails the event. */
    private void recordPayer(JsonNode payload, String paymentCodeId) {
        try {
            JsonNode channel = payload.path("data").path("processedPaymentData").path("channelData");
            String account = channel.path("accountId").asText(null);
            if (account == null || account.isBlank()) return;
            tx.recordPayerFromProvider(paymentCodeId, channel.path("providerId").asText(null), account);
        } catch (RuntimeException e) {
            log.warn("Could not save the paying number for payment code {}: {}", paymentCodeId, e.toString());
        }
    }
'@
$n1 = @'
    /** A paid payment code names the number that paid; it is saved on transfers made without a paying number. Best effort: never fails the event. */
    private void recordPayer(JsonNode payload, String paymentCodeId) {
        try {
            JsonNode data = payload.path("data");
            JsonNode channel = data.path("processedPaymentData").path("channelData");
            String account = channel.path("accountId").asText(null);
            String provider = channel.path("providerId").asText(null);
            if (account == null || account.isBlank()) {   // the event is shaped differently than expected: look for the paying number anywhere in it
                String[] found = findPayer(data, 0);
                if (found == null) {
                    java.util.List<String> names = new java.util.ArrayList<>();
                    collectNames(data, "", 0, names);
                    log.warn("Payment code {} was paid but the event names no paying number (fields seen: {})", paymentCodeId, names);
                    return;
                }
                provider = found[0];
                account = found[1];
            }
            tx.recordPayerFromProvider(paymentCodeId, provider, account);
        } catch (RuntimeException e) {
            log.warn("Could not save the paying number for payment code {}: {}", paymentCodeId, e.toString());
        }
    }

    private static final java.util.Set<String> PAYER_FIELDS =
            java.util.Set.of("accountid", "phonenumber", "msisdn", "payerphone", "payernumber", "payeraccountid", "sourceaccount");

    /** {providerId, number} of the first field that looks like a paying phone number (digits only, 8 to 15 long), searched through the event. */
    private static String[] findPayer(JsonNode node, int depth) {
        if (node == null || depth > 6) return null;
        if (node.isObject()) {
            java.util.Iterator<java.util.Map.Entry<String, JsonNode>> own = node.fields();
            while (own.hasNext()) {
                java.util.Map.Entry<String, JsonNode> e = own.next();
                JsonNode v = e.getValue();
                if (v.isTextual() && PAYER_FIELDS.contains(e.getKey().toLowerCase(java.util.Locale.ROOT))
                        && v.asText().trim().matches("\\+?[0-9 ()-]{8,15}")) {
                    return new String[]{node.path("providerId").asText(null), v.asText().trim()};
                }
            }
            java.util.Iterator<java.util.Map.Entry<String, JsonNode>> kids = node.fields();
            while (kids.hasNext()) {
                String[] r = findPayer(kids.next().getValue(), depth + 1);
                if (r != null) return r;
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                String[] r = findPayer(child, depth + 1);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** Field names only (never values), so a log line can show the shape of an event without any personal data. */
    private static void collectNames(JsonNode node, String prefix, int depth, java.util.List<String> out) {
        if (node == null || !node.isObject() || depth > 3 || out.size() > 40) return;
        node.fields().forEachRemaining(e -> {
            String path = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            out.add(path);
            collectNames(e.getValue(), path, depth + 1, out);
        });
    }
'@
Edit-Text 'src\main\java\com\glr\deenwallet\monime\WebhookController.java' $o1 $n1 'recordPayer robust'
$crlfProject = $files['src\main\java\com\glr\deenwallet\monime\WebhookController.java'].crlf
foreach ($rel in $files.Keys) {
  $f = $files[$rel]; $t = $f.text
  if ($f.crlf) { $t = $t.Replace("`n", "`r`n") }
  [System.IO.File]::WriteAllText($f.path, $t, $utf8)
  Write-Host ('changed   ' + $rel) -ForegroundColor Green
}
foreach ($rel in $newFiles.Keys) {
  $p = Join-Path $root $rel
  New-Item -ItemType Directory -Force -Path (Split-Path $p) | Out-Null
  $t = $newFiles[$rel]
  if ($crlfProject) { $t = $t.Replace("`n", "`r`n") }
  [System.IO.File]::WriteAllText($p, $t, $utf8)
  Write-Host ('added     ' + $rel) -ForegroundColor Green
}
Write-Host ''
Write-Host 'Done. Rebuild and restart the server.' -ForegroundColor Cyan
