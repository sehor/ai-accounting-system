$ErrorActionPreference = 'Stop'
Get-CimInstance Win32_PerfRawData_PerfProc_Process -Filter "Name LIKE 'postgres%'" |
    Select-Object IDProcess, PercentProcessorTime, IOReadBytesPersec, IOWriteBytesPersec |
    ConvertTo-Json -Compress
