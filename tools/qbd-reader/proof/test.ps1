<# Tests qbd-proof.ps1 against an invented QuickBooks company. Run: pwsh -NoProfile -File test.ps1 #>
Set-StrictMode -Version 2.0
$ErrorActionPreference = 'Stop'
$Inv = [Globalization.CultureInfo]::InvariantCulture
$fakeDot = [char]0x00B7
$script:Failed = 0

function Assert-That([bool]$Ok, [string]$What) {
    if ($Ok) { Write-Host "  ok    $What" } else { $script:Failed++; Write-Host "  FAIL  $What" -ForegroundColor Red }
}

# number, full name, type
$FakeAccounts = @(
    @('1000', 'Bank', 'Bank'), @('1200', 'Accounts Receivable', 'AccountsReceivable'),
    @('1300', 'Stock', 'OtherCurrentAsset'), @('1310', 'Stock:Main shop & store', 'OtherCurrentAsset'),
    @('2000', 'Accounts Payable', 'AccountsPayable'), @('2100', 'Payroll Liabilities', 'OtherCurrentLiability'),
    @('3000', 'Capital', 'Equity'), @('3900', 'Profits kept', 'Equity'), @('4000', 'Sales', 'Income'),
    @('5000', 'Cost of Goods Sold', 'CostOfGoodsSold'), @('6000', 'Wages', 'Expense'))

# id, type, date, lines (account, signed amount); the fiscal year starts in July
$FakeBooks = @(
    @('A-1', 'General Journal', '2023-07-01', @(@('Bank', 5000), @('Capital', -5000))),
    @('B-2', 'Bill', '2023-08-10', @(@('Accounts Payable', -900.55), @('Stock:Main shop & store', 900.55))),
    @('C-3', 'Invoice', '2024-06-30', @(@('Accounts Receivable', 1200.10), @('Sales', -1200.10),
        @('Cost of Goods Sold', 300.25), @('Stock:Main shop & store', -300.25))),
    @('D-4', 'Payment', '2024-07-15', @(@('Bank', 1200.10), @('Accounts Receivable', -1200.10))),
    @('E-5', 'Paycheck', '2024-08-31', @(@('Bank', -400), @('Wages', 450.33), @('Payroll Liabilities', -50.33))),
    @('F-6', 'Invoice', '2024-09-01', @(@('Accounts Receivable', 0), @('Sales', 0))),
    @('G-7', 'Invoice', '2025-01-20', @(@('Accounts Receivable', 77.77), @('Sales', -77.77))))

function New-FakeQuickBooks([hashtable]$Break) {
    $fake = New-Object PSObject -Property @{ Break = $Break; Sent = (New-Object System.Collections.ArrayList); Closed = $false }
    $fake | Add-Member ScriptMethod OpenConnection2 { param($a, $b, $c) }
    $fake | Add-Member ScriptMethod BeginSession { param($f, $m)
        if ($this.Break.ContainsKey('Dialog')) { throw 'HRESULT 0x80040414' }; 'ticket' }
    $fake | Add-Member ScriptMethod EndSession { param($t) }
    $fake | Add-Member ScriptMethod CloseConnection { $this.Closed = $true }
    $fake | Add-Member ScriptMethod Versions { '1.0', '9.0', '13.0', '17.0', 'CA3.0' }
    $fake | Add-Member ScriptMethod ProcessRequest { param($t, $xml) Get-FakeAnswer $this $xml }
    $fake
}

function Get-FakeAnswer($Fake, [string]$Xml) {
    $doc = [xml]$Xml
    $rq = $doc.SelectSingleNode('/QBXML/QBXMLMsgsRq/*')
    [void]$Fake.Sent.Add($rq.LocalName)
    $e = { param($s) [Security.SecurityElement]::Escape([string]$s) }
    $money = { param($v) ([decimal]$v).ToString('0.00', $Inv) }
    $body = ''
    switch ($rq.LocalName) {
        'HostQueryRq' { $body = '<HostRet><ProductName>Fake Premier</ProductName><MajorVersion>30</MajorVersion><MinorVersion>0</MinorVersion><Country>US</Country></HostRet>' }
        'CompanyQueryRq' { $body = '<CompanyRet><IsSampleCompany>true</IsSampleCompany><FirstMonthFiscalYear>July</FirstMonthFiscalYear></CompanyRet>' }
        'AccountQueryRq' {
            foreach ($a in $FakeAccounts) {
                $special = ''
                if ($a[0] -eq '3900') { $special = '<SpecialAccountType>RetainedEarnings</SpecialAccountType>' }
                $body += '<AccountRet><Name>' + (& $e ($a[1] -split ':')[-1]) + '</Name><FullName>' + (& $e $a[1]) +
                    '</FullName><AccountType>' + $a[2] + '</AccountType>' + $special + '<AccountNumber>' + $a[0] + '</AccountNumber></AccountRet>'
            }
        }
        'TransactionQueryRq' { foreach ($id in $rq.SelectNodes('TxnID')) { $body += '<TransactionRet><TxnID>' + $id.InnerText + '</TxnID></TransactionRet>' } }
        'GeneralSummaryReportQueryRq' {
            $to = $rq.SelectSingleNode('ReportPeriod/ToReportDate').InnerText
            $day = [datetime]::ParseExact($to, 'yyyy-MM-dd', $Inv)
            $year = New-Object DateTime $day.Year, 7, 1
            if ($year -gt $day) { $year = $year.AddYears(-1) }
            $year = $year.ToString('yyyy-MM-dd', $Inv)
            $sum = @{}
            foreach ($t in $FakeBooks) {
                if ([string]::CompareOrdinal($t[2], $to) -gt 0) { continue }
                foreach ($l in $t[3]) {
                    $name = $l[0]
                    $type = ($FakeAccounts | Where-Object { $_[1] -eq $name })[2]
                    if ([string]::CompareOrdinal($t[2], $year) -lt 0 -and @('Income', 'CostOfGoodsSold', 'Expense') -contains $type) { $name = 'Profits kept' }
                    if (-not $sum.ContainsKey($name)) { $sum[$name] = [decimal]0 }
                    $sum[$name] += [decimal]$l[1]
                }
            }
            if ($Fake.Break.ContainsKey('Cent') -and $sum.ContainsKey('Bank')) { $sum['Bank'] += [decimal]0.01 }
            $rows = ''
            foreach ($k in $sum.Keys) {
                if ($sum[$k] -eq 0) { continue }
                $debit = ''; $credit = ''
                if ($sum[$k] -gt 0) { $debit = ' value="' + (& $money $sum[$k]) + '"' } else { $credit = ' value="' + (& $money (-$sum[$k])) + '"' }
                $rows += '<DataRow rowNumber="1"><RowData rowType="account" value="' + (& $e $k) + '"/><ColData colID="1" value="x"/><ColData colID="2"' + $debit + '/><ColData colID="3"' + $credit + '/></DataRow>'
            }
            $body = '<ReportRet><ColDesc colID="1" dataType="STRTYPE"><ColTitle titleRow="1"/><ColType>Label</ColType></ColDesc>' +
                '<ColDesc colID="2" dataType="AMTTYPE"><ColTitle titleRow="1" value="Jan 31, 24"/><ColTitle titleRow="2" value="Debit"/><ColType>Amount</ColType></ColDesc>' +
                '<ColDesc colID="3" dataType="AMTTYPE"><ColTitle titleRow="1"/><ColTitle titleRow="2" value="Credit"/><ColType>Amount</ColType></ColDesc>' +
                '<ReportData>' + $rows + '<TotalRow rowNumber="9"><ColData colID="2" value="99999.00"/></TotalRow></ReportData></ReportRet>'
        }
        'GeneralDetailReportQueryRq' {
            $from = $rq.SelectSingleNode('ReportPeriod/FromReportDate').InnerText
            $to = $rq.SelectSingleNode('ReportPeriod/ToReportDate').InnerText
            $cols = @($rq.SelectNodes('IncludeColumn') | ForEach-Object { $_.InnerText })
            $desc = ''
            for ($i = 0; $i -lt $cols.Count; $i++) { $desc += '<ColDesc colID="' + ($i + 1) + '" dataType="STRTYPE"><ColType>' + $cols[$i] + '</ColType></ColDesc>' }
            $rows = ''
            foreach ($t in $FakeBooks) {
                if ([string]::CompareOrdinal($t[2], $from) -lt 0 -or [string]::CompareOrdinal($t[2], $to) -gt 0) { continue }
                if ($Fake.Break.ContainsKey('Missing') -and $t[0] -eq $Fake.Break['Missing']) { continue }
                $n = 0
                foreach ($l in $t[3]) {
                    $n++
                    $number = ($FakeAccounts | Where-Object { $_[1] -eq $l[0] })[0]
                    $cells = @{ Account = "$number $fakeDot " + ($l[0] -split ':')[-1]; Memo = 'old &#x1; memo' }
                    if ($n -eq 1) {
                        $cells['TxnType'] = $t[1]; $cells['Date'] = $t[2]; $cells['TxnNumber'] = $t[0].Substring(2)
                        if (-not $Fake.Break.ContainsKey('NoId')) { $cells['TxnID'] = $t[0] }
                    }
                    if ($l[1] -gt 0) { $cells['Debit'] = (& $money $l[1]) } elseif ($l[1] -lt 0) { $cells['Credit'] = (& $money (-$l[1])) }
                    $rows += '<DataRow rowNumber="1">'
                    for ($i = 0; $i -lt $cols.Count; $i++) {
                        if (-not $cells.ContainsKey($cols[$i])) { continue }
                        $v = $cells[$cols[$i]]
                        if ($cols[$i] -ne 'Memo') { $v = & $e $v }
                        $rows += '<ColData colID="' + ($i + 1) + '" value="' + $v + '"/>'
                    }
                    $rows += '</DataRow>'
                }
                $rows += '<SubtotalRow rowNumber="1"><ColData colID="11" value="1.00"/></SubtotalRow>'
            }
            $body = "<ReportRet>$desc<ReportData>$rows</ReportData></ReportRet>"
        }
        default { throw "The fake does not know $($rq.LocalName)" }
    }
    '<?xml version="1.0" ?><QBXML><QBXMLMsgsRs><' + ($rq.LocalName -replace 'Rq$', 'Rs') + ' statusCode="0" statusSeverity="Info" statusMessage="ok">' +
        $body + '</' + ($rq.LocalName -replace 'Rq$', 'Rs') + '></QBXMLMsgsRs></QBXML>'
}

$temp = Join-Path ([IO.Path]::GetTempPath()) ('qbd-test-' + [guid]::NewGuid().ToString('N'))
function Invoke-Reader([hashtable]$Break, [hashtable]$More = @{}) {
    $fake = New-FakeQuickBooks $Break
    $dir = Join-Path $temp ([guid]::NewGuid().ToString('N'))
    & (Join-Path $PSScriptRoot 'qbd-proof.ps1') -Processor $fake -OutDir $dir -To '2025-02-10' @More 6>$null | Out-Null
    $file = Join-Path $dir 'summary.txt'
    $text = ''
    if (Test-Path $file) { $text = [IO.File]::ReadAllText($file) }
    @{ Fake = $fake; Text = $text; Dir = $dir }
}

try {
    # Another Windows language must not change how amounts and dates are read
    [Threading.Thread]::CurrentThread.CurrentCulture = New-Object Globalization.CultureInfo 'de-DE'

    Write-Host 'Clean books'
    $r = Invoke-Reader @{}
    $t = $r.Text
    Assert-That ($t -match '(?m)^1\. .*YES\s*$') 'every line has an ID and balances'
    Assert-That ($t -match '(?m)^2\. .*YES\s*$') 'equal to the trial balance over two fiscal years'
    Assert-That ($t -match 'Period:\s+2023-07-01 to 2025-02-10') 'finds the first fiscal year'
    Assert-That ($t -match 'Interface version:\s+13\.0,') 'takes the highest version it knows'
    Assert-That ($t -match 'ID taken from the line above:\s+10\b') 'later lines take the ID over'
    Assert-That ($t -match 'Payroll transactions read:\s+1\b') 'payroll is counted'
    Assert-That ($t -match 'Account labels not recognised:\s+0\b') 'numbered and sub-accounts are recognised'
    Assert-That ($t -match 'Trial balances compared:\s+20\b') 'compares every month-end'
    Assert-That ($t -match 'Found again by ID:\s+5 of 5') 'asks for transactions by ID'
    Assert-That ($t -notmatch 'Wages|Capital|5000|1200\.10|Main shop') 'the summary holds no names and no amounts'
    Assert-That (@($r.Fake.Sent | Where-Object { $_ -cnotmatch 'QueryRq$' }).Count -eq 0) 'sends queries only'
    Assert-That $r.Fake.Closed 'closes the connection'

    Write-Host 'Year-ends only'
    $t = (Invoke-Reader @{} @{ Compare = 'Year' }).Text
    Assert-That ($t -match 'Trial balances compared:\s+2\b' -and $t -match '(?m)^2\. .*YES\s*$') 'compares each year-end and the last day'

    Write-Host 'Broken on purpose'
    $r = Invoke-Reader @{ Cent = 1 }
    Assert-That ($r.Text -match '(?m)^2\. .*NO\s*$') 'one cent of difference is found'
    $csv = @(Import-Csv (Join-Path $r.Dir 'private/differences.csv'))
    Assert-That ($csv.Count -eq 20 -and $csv[0].Account -eq 'Bank' -and $csv[0].Difference -eq '0.01') 'and named in the private folder'
    $t = (Invoke-Reader @{ Missing = 'E-5' }).Text
    Assert-That ($t -match '(?m)^2\. .*NO\s*$' -and $t -match 'Payroll transactions read:\s+none') 'payroll that QuickBooks holds back is found'
    $t = (Invoke-Reader @{ NoId = 1 }).Text
    Assert-That ($t -match '(?m)^1\. .*NO\s*$' -and $t -match '(?m)^2\. .*YES\s*$') 'missing IDs are reported, totals still checked'
    $t = (Invoke-Reader @{} @{ From = '2024-07-01' }).Text
    Assert-That ($t -match '(?m)^2\. .*NOT CHECKED') 'a later first day is not called a success'

    Write-Host 'QuickBooks refuses'
    $r = Invoke-Reader @{ Dialog = 1 }
    Assert-That ($r.Text -eq '' -and (Get-Content -Raw (Join-Path $r.Dir 'private/error.txt')) -match 'window is open') 'says what to do'
} finally {
    if (Test-Path $temp) { Remove-Item -Recurse -Force $temp }
}
if ($script:Failed -gt 0) { Write-Host "$($script:Failed) failed" -ForegroundColor Red; exit 1 }
Write-Host 'All passed'
