param([Parameter(Mandatory=$true)][string]$Node, [Parameter(Mandatory=$true)][string]$Firebase, [Parameter(Mandatory=$true)][string]$Config)
$ErrorActionPreference = 'Stop'
# The guardian joins a kill-on-close job before launching Firebase. Its children
# inherit the job, so even an early CLI exit cannot orphan an emulator process.
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class FirebaseJob {
    [StructLayout(LayoutKind.Sequential)] public struct Basic {
        public long PerProcessUserTimeLimit, PerJobUserTimeLimit;
        public uint LimitFlags;
        public UIntPtr MinimumWorkingSetSize, MaximumWorkingSetSize;
        public uint ActiveProcessLimit;
        public UIntPtr Affinity;
        public uint PriorityClass, SchedulingClass;
    }
    [StructLayout(LayoutKind.Sequential)] public struct Io {
        public ulong ReadOperationCount, WriteOperationCount, OtherOperationCount;
        public ulong ReadTransferCount, WriteTransferCount, OtherTransferCount;
    }
    [StructLayout(LayoutKind.Sequential)] public struct Extended {
        public Basic BasicLimitInformation;
        public Io IoInfo;
        public UIntPtr ProcessMemoryLimit, JobMemoryLimit, PeakProcessMemoryUsed, PeakJobMemoryUsed;
    }
    [DllImport("kernel32.dll", SetLastError=true)] public static extern IntPtr CreateJobObject(IntPtr attributes, string name);
    [DllImport("kernel32.dll", SetLastError=true)] public static extern bool SetInformationJobObject(IntPtr job, int infoClass, ref Extended info, uint length);
    [DllImport("kernel32.dll", SetLastError=true)] public static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
    [DllImport("kernel32.dll", SetLastError=true)] public static extern bool CloseHandle(IntPtr handle);
}
"@
$job = [FirebaseJob]::CreateJobObject([IntPtr]::Zero, $null)
if ($job -eq [IntPtr]::Zero) { throw 'CreateJobObject failed' }
try {
    $info = New-Object FirebaseJob+Extended
    $info.BasicLimitInformation.LimitFlags = 0x2000
    if (-not [FirebaseJob]::SetInformationJobObject($job, 9, [ref]$info, [uint32][Runtime.InteropServices.Marshal]::SizeOf($info))) { throw 'SetInformationJobObject failed' }
    if (-not [FirebaseJob]::AssignProcessToJobObject($job, (Get-Process -Id $PID).Handle)) { throw 'AssignProcessToJobObject failed' }
    & $Node $Firebase emulators:start --config $Config --project demo-itur --only firestore,auth,functions
    $result = $LASTEXITCODE
} finally {
    [void][FirebaseJob]::CloseHandle($job)
}
exit $result
