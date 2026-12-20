$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Speech
$dir = Join-Path $PSScriptRoot '../.tools/relay-fixtures'
New-Item -ItemType Directory -Path $dir -Force | Out-Null
$lines = @(
'What is two plus three? Give just the answer.',
'Search the web for the Perth cricket test between Australia and New Zealand in December twenty twenty six. Tell me the result and all three innings scores.',
'Search the web for the Delhi weather forecast for December twentieth twenty twenty six. Use the Indian Meteorological Department bulletin issued December eighteenth. Give the temperature ranges.',
'Search the web for recent Nvidia news from the Associated Press on December eighteenth twenty twenty six. What happened with Jensen Huang and the board?',
'Search the web for Nvidia revenue in the third quarter of fiscal twenty twenty seven. Check the reported number against two independent sources and name them.',
'Perth cricket test ka result batao, Australia versus New Zealand, December twenty twenty six. Please tell me the final score.',
'Search the web for Nvidia revenue in the third quarter of fiscal twenty twenty seven. Actually, cancel that. Search for the Perth cricket Test between Australia and New Zealand in December twenty twenty six instead. Give the result.',
'Search the web for Nvidia revenue in the third quarter of fiscal twenty twenty seven. Verify the number with two independent sources.',
'Go to sleep.'
)
$format = [System.Speech.AudioFormat.SpeechAudioFormatInfo]::new(48000,16,1)
for ($i=0;$i -lt $lines.Count;$i++) {
 $v=[System.Speech.Synthesis.SpeechSynthesizer]::new()
 $stream=[IO.MemoryStream]::new()
 try {
  $v.Rate=1
  $v.SetOutputToAudioStream($stream,$format)
  $v.Speak($lines[$i])
  $v.SetOutputToNull()
  $pcm=$stream.ToArray()
  if ($pcm.Length -lt 9600) {throw "No recording $i"}
  $end=$pcm.Length-2
  while ($end -gt 0 -and [Math]::Abs([int][BitConverter]::ToInt16($pcm,$end)) -lt 160) {$end-=2}
  $file=Join-Path $dir "$i.pcm"
  [IO.File]::WriteAllBytes($file,$pcm)
  "$i $($pcm.Length) $([Math]::Ceiling($end/96)) $((Get-FileHash $file).Hash)"
 } finally {$v.Dispose();$stream.Dispose()}
}
