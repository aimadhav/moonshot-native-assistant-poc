$ErrorActionPreference = "Stop"
$dir = Join-Path $PSScriptRoot '../evidence/latency'
$markdown = [IO.File]::ReadAllText((Join-Path $dir 'Session.md'))
$markdown = ($markdown -split '<!-- relay-tables -->',2)[0]
$body = (ConvertFrom-Markdown -InputObject $markdown).Html
$review = ''
$reviewNav = ''
if ($markdown.Contains('<!-- relay-continuation -->')) {
    $review = [IO.File]::ReadAllText((Join-Path $dir '../relay/review.html.inc'))
    $reviewNav = '<a href="#continued">Sections 16–25</a><a href="#audio-review">Listen to 35 trials</a>'
    $body = $body.Replace('<!-- relay-continuation -->','<div id="continued"></div>')
}
$extra = (ConvertFrom-Markdown -Path "$dir/README.md").Html
$rows = @(Import-Csv "$dir/trials.csv")
$summary = @(Import-Csv "$dir/medians.csv")
$table = ($summary | Select-Object name,n,end,firstDelta,firstSearch,searches,request,input,cached,output,p95 | ConvertTo-Html -Fragment) -join "`n"
$chart = foreach ($r in $summary) {
    $w = [Math]::Round([int]$r.end/180,2)
    $label = "{0:N2}" -f ([int]$r.end / 1000)
    "<div class='bar'><span>$($r.name)</span><div><i style='width:$w%'></i></div><b>$label s</b></div>"
}
$session = $body.Replace('<table>', '<div class="scroll"><table>').Replace('</table>', '</table></div>')
$doc = @"
<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Moonshot • Redmi engineering notebook</title>
<style>
*{box-sizing:border-box}body{margin:auto;max-width:1000px;color:#14283b;background:#f7f9fb;font:17px/1.67 system-ui,sans-serif;padding:3vw 5vw 10vw}
h1,h2,h3{letter-spacing:-.035em;line-height:1.17;text-wrap:balance} h1{font-size:clamp(2rem,5vw,3.6rem)}h2{font-size:1.7rem}h3{font-size:1.45rem;border-top:1px solid #c6d3da;padding-top:1.3em;margin-top:2em}
a{color:#006f71;overflow-wrap:anywhere}p{max-width:79ch}nav{display:flex;flex-wrap:wrap;gap:1rem;font-size:.9rem}small{font-weight:700;color:#006f71;letter-spacing:.09em}
table{font-size:.87rem;border-collapse:collapse;width:100%;font-variant-numeric:tabular-nums;background:white}td,th{padding:.6rem;border-bottom:1px solid #cad8e0;text-align:left}th{background:#12334b;color:white}tr:nth-child(even){background:#eaf1f4}
.scroll{overflow-x:auto;margin:1em 0}details{padding:1em;background:#eaf1f4;margin:1.5em 0}summary{cursor:pointer;font-weight:700}
.bar{display:grid;grid-template-columns:8em 1fr 5em;gap:1rem;align-items:center;font-size:.9em;font-variant-numeric:tabular-nums;margin:.38em 0}.bar div{background:#dfe7ee}.bar i{display:block;height:.9em;background:#007c78}.bar b{text-align:right}
@media print{body{font-size:11pt;padding:0;background:white}h3,h2{break-after:avoid}tr,.bar{break-inside:avoid}.scroll{overflow:visible}nav,details{display:none}th{background:#eee;color:black}*{print-color-adjust:exact}}
</style><body><small>MOONSHOT / ANDROID / 20 DEC 2026</small>
<nav><a href="#story">Experiment journal</a><a href="#timings">Timings</a><a href="#appendix">Technical appendix</a>$reviewNav</nav>
<main id="story">$session$review</main>
<section id="timings"><h2>Worker completion medians</h2><p>Each bar starts at turn submission. Voice latency and startup preparation are excluded. The final pooled bar reuses four batches and adds no new trials.</p>
$($chart -join "`n")
<details><summary>Show timing and token table</summary><p>Times in milliseconds. Delta means first text fragment. Request means first generation stream. Searches are totals. Token counts are per-turn medians.</p><div class="scroll">$table</div></details></section>
<section id="appendix"><details><summary>Technical appendix and references</summary>$extra</details></section>
</body></html>
"@
[IO.File]::WriteAllText((Join-Path $dir "Session.html"),$doc)
