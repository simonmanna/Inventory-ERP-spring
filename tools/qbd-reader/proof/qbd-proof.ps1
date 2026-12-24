<#
    QuickBooks Desktop proof reader (step 0 of the QuickBooks migration tool).

    Answers three questions about one company file, before the real reader is built:
      1. Does the Journal report give every posting line with a transaction ID, payroll included?
      2. Do those lines add up to the QuickBooks trial balance at every month-end?
      3. Can the file be read month by month, and how long does it take?

    It sends queries only (see Send-Query) and never connects to the internet or the ERP.
    summary.txt holds counts and timings only: no names, no amounts. The folder "private" holds client data.

    Must run on Windows PowerShell 5.1: ASCII only, no newer syntax.
#>
param(
    # Full path of the .qbw file; empty = the company that is open in QuickBooks.
    [string]$CompanyFile = '',
    # First and last day, yyyy-MM-dd. Without From the first year with a balance is searched.
    [string]$From = '',
    [string]$To = '',
    # Compare the trial balance at each month-end, or only at each year-end (faster).
    [ValidateSet('Month', 'Year')][string]$Compare = 'Month',
    [string]$OutDir = '',
    # Tests only: an object that answers like QuickBooks.
    [object]$Processor = $null
)
Set-StrictMode -Version 2.0
$ErrorActionPreference = 'Stop'

$AppName = 'ERP QuickBooks proof reader'
$MaxVersion = [decimal]16
$Inv = [Globalization.CultureInfo]::InvariantCulture
$ProfitAndLoss = @('Income', 'CostOfGoodsSold', 'Expense', 'OtherIncome', 'OtherExpense')
$JournalColumns = @('TxnID', 'TxnNumber', 'TxnType', 'Date', 'RefNumber', 'Name', 'SourceName', 'Memo', 'Account',
    'Class', 'Debit', 'Credit', 'ModifiedTime')

# ---------------------------------------------------------------- small helpers

function Format-Day([datetime]$Day) { $Day.ToString('yyyy-MM-dd', $Inv) }

function Read-Day([string]$Text) { [datetime]::ParseExact($Text, 'yyyy-MM-dd', $Inv) }

function Read-Amount([string]$Text) {
    if ([string]::IsNullOrEmpty($Text) -or $Text.Trim() -eq '') { return [decimal]0 }
    [decimal]::Parse($Text.Trim(), [Globalization.NumberStyles]::Number, $Inv)
}

function Protect-Xml([string]$Text) { [Security.SecurityElement]::Escape($Text) }

function Read-Child($Node, [string]$Name) {
    $child = $Node.SelectSingleNode($Name)
    if ($null -eq $child) { '' } else { $child.InnerText }
}

function Add-To($Table, [string]$Key, $Value) {
    if ($Table.ContainsKey($Key)) { $Table[$Key] += $Value } else { $Table[$Key] = $Value }
}

# ---------------------------------------------------------------- QuickBooks session

$script:Rp = $null
$script:Ticket = $null
$script:Version = ''
$script:Requests = 0

# "13.0" for US editions, "CA3.0" or "UK2.0" for others.
function Select-Version($Offered) {
    $plain = @($Offered | Where-Object { $_ -match '^\d+(\.\d+)?$' } |
        Where-Object { [decimal]::Parse($_, $Inv) -le $MaxVersion } |
        Sort-Object { [decimal]::Parse($_, $Inv) })
    if ($plain.Count -gt 0) { return $plain[-1] }
    $regional = @($Offered | Where-Object { $_ -match '^[A-Z]{2}\d+(\.\d+)?$' } |
        Sort-Object { [decimal]::Parse($_.Substring(2), $Inv) })
    if ($regional.Count -gt 0) { return $regional[-1] }
    throw 'QuickBooks names no version of its interface that this program knows.'
}

# The only way to QuickBooks. Anything that is not a query is refused here.
function Send-Query([string]$Name, [string]$Body) {
    if ($Name -cnotmatch '^[A-Za-z]+QueryRq$') { throw "Refused: $Name is not a query" }
    $request = '<?xml version="1.0" encoding="utf-8"?><?qbxml version="' + $script:Version + '"?>' +
        '<QBXML><QBXMLMsgsRq onError="stopOnError"><' + $Name + ' requestID="1">' + $Body + '</' + $Name +
        '></QBXMLMsgsRq></QBXML>'
    $script:Requests++
    $answer = [string]$script:Rp.ProcessRequest($script:Ticket, $request)
    # Old memos can hold control characters that are not allowed in XML.
    $answer = $answer -replace '&#(x0*([0-8BbCcEeFf]|1[0-9A-Fa-f])|0*([0-8]|1[124-9]|2[0-9]|3[01]));', ' '
    $answer = $answer -replace '[\x00-\x08\x0B\x0C\x0E-\x1F]', ' '
    $doc = New-Object System.Xml.XmlDocument
    $doc.XmlResolver = $null
    $doc.LoadXml($answer)
    $rs = $doc.SelectSingleNode('/QBXML/QBXMLMsgsRs/*')
    if ($null -eq $rs) { throw "QuickBooks gave no answer to $Name" }
    $code = $rs.GetAttribute('statusCode')
    # 1 = nothing found, which is an answer and not an error
    if ($code -ne '0' -and $code -ne '1') {
        throw ("QuickBooks refused $Name (code $code): " + $rs.GetAttribute('statusMessage'))
    }
    $rs
}

function Open-QuickBooks {
    if ($null -ne $Processor) {
        $script:Rp = $Processor
    } else {
        $script:Rp = New-Object -ComObject 'QBXMLRP2.RequestProcessor'
    }
    $script:Rp.OpenConnection2('', $AppName, 1)          # 1 = QuickBooks on this PC
    $script:Ticket = $script:Rp.BeginSession($CompanyFile, 2)  # 2 = single- or multi-user, as it is open
    if ($null -ne $Processor) { $offered = $script:Rp.Versions() } else {
        $offered = $script:Rp.QBXMLVersionsForSession($script:Ticket)
    }
    $script:Version = Select-Version @($offered)
}

function Close-QuickBooks {
    if ($null -eq $script:Rp) { return }
    try { if ($null -ne $script:Ticket) { $script:Rp.EndSession($script:Ticket) } } catch { }
    try { $script:Rp.CloseConnection() } catch { }
}

function Get-Hint([string]$Message) {
    if ($Message -match '80040154|REGDB_E_CLASSNOTREG|class not registered|Cannot find type|retrieving the COM class') {
        return 'QuickBooks Desktop, or its interface (QBXMLRP2), is not installed on this PC.'
    }
    if ($Message -match '80040408') { return 'QuickBooks could not start. Open it with the company file first.' }
    if ($Message -match '80040414') { return 'A window is open inside QuickBooks. Close it and start again.' }
    if ($Message -match '8004040A') { return 'Another company file is open. Open the right one and start again.' }
    if ($Message -match '80040418|80040420|permission|not allowed|certificate') {
        return 'QuickBooks did not allow access. Log in as Admin in single-user mode and allow it when asked.'
    }
    'See "If something goes wrong" in README.md.'
}

# ---------------------------------------------------------------- reports

function Get-Columns($Report) {
    $columns = @()
    foreach ($c in $Report.SelectNodes('ColDesc')) {
        $titles = @($c.SelectNodes('ColTitle') | ForEach-Object { $_.GetAttribute('value') } | Where-Object { $_ })
        $columns += New-Object PSObject -Property @{
            Id = $c.GetAttribute('colID'); Type = (Read-Child $c 'ColType'); Title = ($titles -join ' / ')
        }
    }
    , $columns
}

function Get-Accounts {
    $rs = Send-Query 'AccountQueryRq' '<ActiveStatus>All</ActiveStatus>'
    $accounts = @()
    foreach ($a in $rs.SelectNodes('AccountRet')) {
        $accounts += New-Object PSObject -Property @{
            FullName = (Read-Child $a 'FullName'); Name = (Read-Child $a 'Name')
            Number = (Read-Child $a 'AccountNumber'); Type = (Read-Child $a 'AccountType')
            Special = (Read-Child $a 'SpecialAccountType')
        }
    }
    , $accounts
}

# Reports write an account as its full name, its short name, or "1100 <dot> Name", depending on the preferences.
# A label that fits two accounts is left out, so it shows up as unresolved instead of as a wrong match.
function New-AccountIndex($Accounts) {
    $dot = ' ' + [char]0x00B7 + ' '
    $sure = @{}
    $short = @{}
    foreach ($a in $Accounts) {
        $sure[$a.FullName] = $a.FullName
        if ($a.Number) {
            $sure[$a.Number + $dot + $a.FullName] = $a.FullName
            $labels = @($a.Name, ($a.Number + $dot + $a.Name), ($a.Number + ' ' + $a.Name))
        } else {
            $labels = @($a.Name)
        }
        foreach ($l in $labels) {
            if (-not $short.ContainsKey($l)) { $short[$l] = $a.FullName }
            elseif ($short[$l] -ne $a.FullName) { $short[$l] = '' }
        }
    }
    foreach ($l in @($short.Keys)) {
        if ($short[$l] -and -not $sure.ContainsKey($l)) { $sure[$l] = $short[$l] }
    }
    $sure
}

$script:Unresolved = @{}
function Resolve-Account([string]$Label, $Index) {
    $text = $Label.Trim()
    if ($Index.ContainsKey($text)) { return $Index[$text] }
    # "1000 <dot> Parent:1100 <dot> Child": drop the numbers of every level
    $dot = [string][char]0x00B7
    $names = @($text -split ':' | ForEach-Object {
        $at = $_.IndexOf($dot); if ($at -ge 0) { $_.Substring($at + 1).Trim() } else { $_.Trim() } })
    $path = $names -join ':'
    if ($Index.ContainsKey($path)) { return $Index[$path] }
    Add-To $script:Unresolved $text 1
    '? ' + $text
}

# The trial balance: account -> debit minus credit.
function Get-TrialBalance([datetime]$YearStart, [datetime]$Day, $Index) {
    $rs = Send-Query 'GeneralSummaryReportQueryRq' ('<GeneralSummaryReportType>TrialBalance</GeneralSummaryReportType>' +
        '<DisplayReport>false</DisplayReport><ReportPeriod><FromReportDate>' + (Format-Day $YearStart) +
        '</FromReportDate><ToReportDate>' + (Format-Day $Day) + '</ToReportDate></ReportPeriod>' +
        '<ReportBasis>Accrual</ReportBasis>')
    $balances = @{}
    $report = $rs.SelectSingleNode('ReportRet')
    if ($null -eq $report) { return $balances }
    $debit = ''
    $credit = ''
    foreach ($c in (Get-Columns $report)) {
        if ($c.Type -eq 'Debit' -or $c.Title -match 'Debit') { $debit = $c.Id }
        if ($c.Type -eq 'Credit' -or $c.Title -match 'Credit') { $credit = $c.Id }
    }
    if (-not $debit -or -not $credit) { throw 'The trial balance has no debit and credit columns' }
    foreach ($row in $report.SelectNodes('ReportData/DataRow')) {
        $label = ''
        $data = $row.SelectSingleNode('RowData')
        if ($null -ne $data -and $data.GetAttribute('rowType') -eq 'account') { $label = $data.GetAttribute('value') }
        $value = [decimal]0
        foreach ($cell in $row.SelectNodes('ColData')) {
            $id = $cell.GetAttribute('colID')
            if ($id -eq $debit) { $value += Read-Amount $cell.GetAttribute('value') }
            elseif ($id -eq $credit) { $value -= Read-Amount $cell.GetAttribute('value') }
            elseif (-not $label) { $label = $cell.GetAttribute('value') }
        }
        if ($value -ne 0) { Add-To $balances (Resolve-Account $label $Index) $value }
    }
    $balances
}

# The posting lines of a period. The Journal report may state the transaction only on its first line; the lines after
# it then take it over, until the subtotal that ends the transaction. OwnId says which of the two it was.
function Get-Journal([datetime]$First, [datetime]$Last) {
    $body = '<GeneralDetailReportType>Journal</GeneralDetailReportType><DisplayReport>false</DisplayReport>' +
        '<ReportPeriod><FromReportDate>' + (Format-Day $First) + '</FromReportDate><ToReportDate>' + (Format-Day $Last) +
        '</ToReportDate></ReportPeriod><ReportPostingStatusFilter>Posting</ReportPostingStatusFilter>'
    foreach ($c in $JournalColumns) { $body += '<IncludeColumn>' + $c + '</IncludeColumn>' }
    $body += '<ReportBasis>Accrual</ReportBasis>'
    $rs = Send-Query 'GeneralDetailReportQueryRq' $body
    $script:LastAnswer = $rs.OwnerDocument
    $lines = New-Object System.Collections.ArrayList
    $columns = @()
    $report = $rs.SelectSingleNode('ReportRet')
    if ($null -ne $report) {
        $columns = Get-Columns $report
        $typeOf = @{}
        foreach ($c in $columns) { $typeOf[$c.Id] = $c.Type }
        $head = @{}
        foreach ($row in $report.SelectNodes('ReportData/*')) {
            if ($row.LocalName -ne 'DataRow') { $head = @{}; continue }
            $cells = @{}
            foreach ($cell in $row.SelectNodes('ColData')) {
                $type = $typeOf[$cell.GetAttribute('colID')]
                if ($type) { $cells[$type] = $cell.GetAttribute('value') }
            }
            $own = $cells.ContainsKey('TxnID') -and $cells['TxnID'] -ne ''
            # another number or type without an ID is another transaction, not a further line of this one
            $starts = $own
            foreach ($k in 'TxnNumber', 'TxnType') {
                if ($cells.ContainsKey($k) -and $cells[$k] -ne '' -and $head.ContainsKey($k) -and
                    $head[$k] -ne $cells[$k]) { $starts = $true }
            }
            if ($starts -or $head.Count -eq 0) { $head = $cells }
            $line = @{ OwnId = $own }
            foreach ($k in $JournalColumns) {
                $line[$k] = ''
                if ($cells.ContainsKey($k)) { $line[$k] = $cells[$k] }
            }
            foreach ($k in 'TxnID', 'TxnNumber', 'TxnType', 'Date', 'RefNumber') {
                if ($line[$k] -eq '' -and $head.ContainsKey($k)) { $line[$k] = $head[$k] }
            }
            if ($line['Account'] -eq '' -and $line['Debit'] -eq '' -and $line['Credit'] -eq '') { continue }
            [void]$lines.Add($line)
        }
    }
    @{ Lines = $lines; Columns = $columns }
}

# ---------------------------------------------------------------- the proof

function Get-YearStart([datetime]$Day, [int]$FirstMonth) {
    $start = New-Object DateTime ($Day.Year), $FirstMonth, 1
    if ($start -gt $Day) { $start = $start.AddYears(-1) }
    $start
}

# First day of the first fiscal year in use: going back until two years in a row begin without any balance.
function Find-Start([datetime]$Last, [int]$FirstMonth, $Index) {
    $start = Get-YearStart $Last $FirstMonth
    $found = $start
    $empty = 0
    for ($i = 0; $i -lt 60 -and $empty -lt 2; $i++) {
        $before = $start.AddDays(-1)
        $tb = Get-TrialBalance (Get-YearStart $before $FirstMonth) $before $Index
        $start = $start.AddYears(-1)
        if ($tb.Count -eq 0) { $empty++ } else { $empty = 0; $found = $start }
    }
    $found
}

# What the trial balance should show, from the lines read so far.
function Get-Expected($Cumulative, $YearToDate, $TypeOf, [string]$RetainedEarnings) {
    $expected = @{}
    $earlier = [decimal]0
    foreach ($k in $Cumulative.Keys) {
        if ($ProfitAndLoss -contains $TypeOf[$k]) {
            $year = [decimal]0
            if ($YearToDate.ContainsKey($k)) { $year = $YearToDate[$k] }
            if ($year -ne 0) { Add-To $expected $k $year }
            $earlier += $Cumulative[$k] - $year
        } elseif ($Cumulative[$k] -ne 0) {
            Add-To $expected $k $Cumulative[$k]
        }
    }
    # QuickBooks moves the result of earlier years to retained earnings without a transaction
    if ($earlier -ne 0) { Add-To $expected $RetainedEarnings $earlier }
    $expected
}

function Invoke-Proof([string]$Private) {
    $clock = [Diagnostics.Stopwatch]::StartNew()
    $hostRet = (Send-Query 'HostQueryRq' '').SelectSingleNode('HostRet')
    $company = (Send-Query 'CompanyQueryRq' ('<IncludeRetElement>IsSampleCompany</IncludeRetElement>' +
        '<IncludeRetElement>FirstMonthFiscalYear</IncludeRetElement>')).SelectSingleNode('CompanyRet')
    $monthName = Read-Child $company 'FirstMonthFiscalYear'
    $firstMonth = [array]::IndexOf($Inv.DateTimeFormat.MonthNames, $monthName) + 1
    if ($firstMonth -lt 1) { $firstMonth = 1 }

    $accounts = Get-Accounts
    $index = New-AccountIndex $accounts
    $typeOf = @{}
    $retained = ''
    foreach ($a in $accounts) {
        $typeOf[$a.FullName] = $a.Type
        if ($a.Special -eq 'RetainedEarnings') { $retained = $a.FullName }
    }
    if (-not $retained) { $retained = 'Retained Earnings' }

    $last = [datetime]::Today
    if ($To) { $last = Read-Day $To }
    if ($From) { $start = Read-Day $From } else {
        Write-Host 'Looking for the first year ...'
        $start = Find-Start $last $firstMonth $index
    }
    if ($start -gt $last) { throw 'The first day is after the last day' }
    if ($start.Day -ne 1) { throw 'From must be the first day of a month' }
    # Something lies before the first day: only possible when the user chose that day
    $opening = Get-TrialBalance (Get-YearStart $start.AddDays(-1) $firstMonth) $start.AddDays(-1) $index
    $startsEmpty = $opening.Count -eq 0

    $cumulative = @{}
    $yearToDate = @{}
    $types = @{}
    $idMonth = @{}
    $months = @()
    $differences = @()
    $sampleIds = @()
    $total = @{ Lines = 0; Txns = 0; OwnId = 0; TakenOver = 0; NoId = 0; Unbalanced = 0; NoIdTwice = 0 }
    $columnsSeen = ''
    $compared = 0
    $biggest = 0

    $first = $start
    while ($first -le $last) {
        $end = $first.AddMonths(1).AddDays(-1)
        if ($end -gt $last) { $end = $last }
        if ($first.Month -eq $firstMonth) { $yearToDate = @{} }
        Write-Host ('Reading ' + $first.ToString('yyyy-MM', $Inv) + ' ...')
        $watch = [Diagnostics.Stopwatch]::StartNew()
        $journal = Get-Journal $first $end
        $seconds = $watch.Elapsed.TotalSeconds
        $balance = @{}
        $typeOfTxn = @{}
        $sampleId = ''
        foreach ($l in $journal.Lines) {
            $amount = (Read-Amount $l['Debit']) - (Read-Amount $l['Credit'])
            $account = Resolve-Account $l['Account'] $index
            Add-To $cumulative $account $amount
            Add-To $yearToDate $account $amount
            $total.Lines++
            if ($l['OwnId']) { $total.OwnId++ } elseif ($l['TxnID']) { $total.TakenOver++ } else { $total.NoId++ }
            $key = $l['TxnID']
            if (-not $key) { $key = 'no-id|' + $l['TxnType'] + '|' + $l['RefNumber'] + '|' + $l['Date'] + '|' + $l['TxnNumber'] }
            elseif (-not $sampleId) { $sampleId = $key }
            Add-To $balance $key $amount
            $typeOfTxn[$key] = $l['TxnType']
        }
        $open = 0
        foreach ($k in $balance.Keys) {
            if ($balance[$k] -ne 0) { $open++ }
            Add-To $types $typeOfTxn[$k] 1
            # one transaction has one date, so its ID must not come back in another month
            if ($idMonth.ContainsKey($k)) { $total.NoIdTwice++ } else { $idMonth[$k] = 1 }
        }
        $total.Txns += $balance.Count
        $total.Unbalanced += $open
        if ($sampleId -and $sampleIds.Count -lt 5) { $sampleIds += $sampleId }
        if (-not $columnsSeen -and $journal.Columns.Count -gt 0) {
            $columnsSeen = (@($journal.Columns | ForEach-Object { $_.Type }) -join ', ')
        }
        if ($journal.Lines.Count -gt $biggest) {
            $biggest = $journal.Lines.Count
            $script:LastAnswer.Save((Join-Path $Private 'journal-biggest-month.xml'))
        }

        $different = ''
        $yearEnd = $end -eq $last -or $end.AddDays(1).Month -eq $firstMonth
        if ($startsEmpty -and ($Compare -eq 'Month' -or $yearEnd)) {
            $compared++
            $shown = Get-TrialBalance (Get-YearStart $end $firstMonth) $end $index
            $expected = Get-Expected $cumulative $yearToDate $typeOf $retained
            $count = 0
            foreach ($k in @(@($shown.Keys) + @($expected.Keys) | Select-Object -Unique)) {
                $a = [decimal]0
                $b = [decimal]0
                if ($shown.ContainsKey($k)) { $a = $shown[$k] }
                if ($expected.ContainsKey($k)) { $b = $expected[$k] }
                if ($a -ne $b) {
                    $count++
                    $differences += New-Object PSObject -Property @{
                        Day = (Format-Day $end); Account = $k; TrialBalance = $a.ToString($Inv)
                        Journal = $b.ToString($Inv); Difference = ($a - $b).ToString($Inv)
                    }
                }
            }
            $different = [string]$count
        }
        $months += New-Object PSObject -Property @{
            Month = $first.ToString('yyyy-MM', $Inv); Transactions = $balance.Count; Lines = $journal.Lines.Count
            Unbalanced = $open; AccountsDifferent = $different; Seconds = $seconds.ToString('0.0', $Inv)
        }
        $first = $first.AddMonths(1)
    }

    # Are the IDs real? Ask for some of the transactions by ID.
    $byId = 0
    if ($sampleIds.Count -gt 0) {
        $body = ''
        foreach ($id in $sampleIds) { $body += '<TxnID>' + (Protect-Xml $id) + '</TxnID>' }
        try { $byId = (Send-Query 'TransactionQueryRq' $body).SelectNodes('TransactionRet').Count } catch { $byId = -1 }
    }

    $differences | Select-Object Day, Account, TrialBalance, Journal, Difference |
        Export-Csv -Path (Join-Path $Private 'differences.csv') -NoTypeInformation -Encoding UTF8
    @($script:Unresolved.Keys | Sort-Object) | Set-Content -Path (Join-Path $Private 'unresolved-accounts.txt') -Encoding UTF8

    $badMonths = @($months | Where-Object { $_.AccountsDifferent -ne '' -and $_.AccountsDifferent -ne '0' }).Count
    $payroll = 0
    foreach ($t in $types.Keys) { if ($t -match 'Pay ?check|Payroll|Liability|YTD|Year to Date') { $payroll += $types[$t] } }

    $idOk = $total.Lines -gt 0 -and $total.NoId -eq 0 -and $total.Unbalanced -eq 0 -and $total.NoIdTwice -eq 0
    $tbOk = $compared -gt 0 -and $badMonths -eq 0
    $out = @()
    $out += 'QUICKBOOKS PROOF'
    $out += '(counts and timings only: no names and no amounts, safe to send)'
    $out += ''
    $idText = 'NO'
    if ($idOk) { $idText = 'YES' }
    if ($startsEmpty) { $tbText = 'NO' } else { $tbText = 'NOT CHECKED (the chosen first day is not the beginning of the file)' }
    if ($tbOk) { $tbText = 'YES' }
    $out += '1. Every line has a transaction ID and every transaction balances:  ' + $idText
    $out += '2. The lines add up to the trial balance:                           ' + $tbText
    $out += '3. Read month by month, minutes:                                    ' + $clock.Elapsed.TotalMinutes.ToString('0.0', $Inv)
    if ($payroll -gt 0) { $out += '   Payroll transactions read:                                       ' + $payroll }
    else { $out += '   Payroll transactions read:                                       none found' }
    $out += ''
    $out += 'QuickBooks:           ' + (Read-Child $hostRet 'ProductName')
    $out += 'Version, country:     ' + (Read-Child $hostRet 'MajorVersion') + '.' + (Read-Child $hostRet 'MinorVersion') + ', ' + (Read-Child $hostRet 'Country')
    $out += 'Interface version:    ' + $script:Version + ', ' + (8 * [IntPtr]::Size) + ' bit'
    $out += 'Sample company:       ' + (Read-Child $company 'IsSampleCompany')
    $out += 'Fiscal year starts:   ' + $monthName
    $out += 'Period:               ' + (Format-Day $start) + ' to ' + (Format-Day $last)
    $out += 'Accounts:             ' + $accounts.Count
    $out += 'Requests sent:        ' + $script:Requests
    $out += 'Journal columns:      ' + $columnsSeen
    $out += ''
    $out += 'Transactions:                          ' + $total.Txns
    $out += 'Lines:                                 ' + $total.Lines
    $out += '  with their own transaction ID:       ' + $total.OwnId
    $out += '  ID taken from the line above:        ' + $total.TakenOver
    $out += '  without any ID:                      ' + $total.NoId
    $out += 'Transactions that do not balance:      ' + $total.Unbalanced
    $out += 'IDs that occur in two months:          ' + $total.NoIdTwice
    if ($byId -lt 0) { $out += 'Found again by ID:                     query refused' }
    else { $out += 'Found again by ID:                     ' + $byId + ' of ' + $sampleIds.Count }
    $out += 'Account labels not recognised:         ' + $script:Unresolved.Count
    $out += 'Trial balances compared:               ' + $compared
    $out += '  with a difference:                   ' + $badMonths
    $out += ''
    $out += 'Transactions by type:'
    foreach ($t in @($types.Keys | Sort-Object)) { $out += '  ' + $t.PadRight(30) + $types[$t] }
    $out += ''
    $out += 'Month      Transactions     Lines  Unbalanced  Accounts different  Seconds'
    foreach ($m in $months) {
        $out += $m.Month.PadRight(11) + ([string]$m.Transactions).PadLeft(12) + ([string]$m.Lines).PadLeft(10) +
            ([string]$m.Unbalanced).PadLeft(12) + $m.AccountsDifferent.PadLeft(20) + $m.Seconds.PadLeft(9)
    }
    $out
}

# ---------------------------------------------------------------- start

if ($null -eq $Processor -and [IntPtr]::Size -eq 8) {
    # Older QuickBooks registers its interface for 32-bit programs only.
    $registered = $null -ne [Type]::GetTypeFromProgID('QBXMLRP2.RequestProcessor')
    if ($registered) { try { $probe = New-Object -ComObject 'QBXMLRP2.RequestProcessor'; $probe = $null } catch { $registered = $false } }
    $small = Join-Path $env:WINDIR 'SysWOW64\WindowsPowerShell\v1.0\powershell.exe'
    if (-not $registered -and (Test-Path $small)) {
        $pass = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $PSCommandPath)
        foreach ($k in $PSBoundParameters.Keys) { $pass += '-' + $k; $pass += [string]$PSBoundParameters[$k] }
        & $small @pass
        exit $LASTEXITCODE
    }
}

if (-not $OutDir) { $OutDir = Join-Path $PSScriptRoot ('result-' + [datetime]::Now.ToString('yyyyMMdd-HHmmss', $Inv)) }
$privateDir = Join-Path $OutDir 'private'
[void](New-Item -ItemType Directory -Force -Path $privateDir)
$failed = $false
try {
    Open-QuickBooks
    $summary = Invoke-Proof $privateDir
    $summary | Set-Content -Path (Join-Path $OutDir 'summary.txt') -Encoding UTF8
    $summary | Select-Object -First 7 | ForEach-Object { Write-Host $_ }
    Write-Host ''
    Write-Host ('Finished. Send this file:  ' + (Join-Path $OutDir 'summary.txt'))
    Write-Host 'The folder "private" holds client data. Keep it on this PC.'
} catch {
    $failed = $true
    $text = $_.Exception.Message
    Write-Host ('STOPPED: ' + $text) -ForegroundColor Red
    Write-Host (Get-Hint $text)
    ('STOPPED: ' + $text), (Get-Hint $text), $_.ScriptStackTrace |
        Set-Content -Path (Join-Path $privateDir 'error.txt') -Encoding UTF8
} finally {
    Close-QuickBooks
}
if ($failed) { exit 1 }
