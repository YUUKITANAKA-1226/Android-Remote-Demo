param([ValidateRange(0,3)][int]$Slot = 0, [int]$Seconds = 120, [switch]$SelfTest)
Add-Type -AssemblyName System.Windows.Forms,System.Drawing
Add-Type -ReferencedAssemblies System.Windows.Forms,System.Drawing -TypeDefinition @"
using System;
using System.Drawing;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Windows.Forms;
public class PadFlash : Form {
    [StructLayout(LayoutKind.Sequential)]
    struct State { public uint packet; public ushort buttons; public byte lt,rt; public short lx,ly,rx,ry; }
    [DllImport("xinput1_4.dll")] static extern uint XInputGetState(uint slot, out State state);
    [DllImport("winmm.dll")] static extern uint timeBeginPeriod(uint ms);
    [DllImport("winmm.dll")] static extern uint timeEndPeriod(uint ms);
    int count, releases;
    bool down, connected;
    int tick;
    long sampled;
    public PadFlash() {
        FormBorderStyle=FormBorderStyle.None;
        StartPosition=FormStartPosition.Manual;
        Bounds=Screen.PrimaryScreen.Bounds;
        TopMost=true;
        DoubleBuffered=true;
        KeyDown+=(s,e)=>{if(e.KeyCode==Keys.Escape) Close();};
    }
    void Sample(bool pressed, long time) {
        if (pressed==down) return;
        sampled=time;
        down=pressed;
        if(down) count++; else releases++;
        Refresh();
        Console.WriteLine("edge,{0},{1},{2},{3}",count,down?1:0,sampled,Stopwatch.GetTimestamp());
    }
    protected override void OnPaint(PaintEventArgs e) {
        e.Graphics.Clear(down ? Color.FromArgb(152,238,203) : Color.FromArgb(17,30,52));
        // Keep the desktop updating between edges so static-scene duplication
        // cannot hide a short press. The strip does not cross the luma threshold.
        e.Graphics.FillRectangle(Brushes.SteelBlue, (tick*13)%ClientSize.Width, 0, ClientSize.Width/5, 48);
        using(var f=new Font("Segoe UI",42,FontStyle.Bold))
        using(var sf=new StringFormat {Alignment=StringAlignment.Center, LineAlignment=StringAlignment.Center})
            e.Graphics.DrawString(connected ? "A   "+(down?"DOWN":"UP")+"     "+count+" / 20" : "Waiting for XInput",
                f,down ? Brushes.Black : Brushes.White, ClientRectangle,sf);
    }
    public void Run(uint slot, int seconds, bool test) {
        Console.WriteLine("frequency,"+Stopwatch.Frequency);
        if(test) {
            foreach(bool b in new[]{false,true,true,false,false,true,false}) Sample(b,Stopwatch.GetTimestamp());
            if(count!=2 || releases!=2) throw new Exception("edge check");
            return;
        }
        var clock=Stopwatch.StartNew();
        long next=0;
        Show();
        timeBeginPeriod(1);
        try {
            while(Visible && clock.Elapsed.TotalSeconds<seconds) {
                Application.DoEvents();
                State state;
                bool ok=XInputGetState(slot,out state)==0;
                long now=Stopwatch.GetTimestamp();
                if(ok!=connected) {
                    connected=ok;
                    Console.WriteLine("connected,{0},{1},{2}",slot,ok,now);
                    Refresh();
                }
                if(ok) Sample((state.buttons & 0x1000)!=0,now);
                if(clock.ElapsedMilliseconds>=next) {
                    tick++;
                    Invalidate();
                    next=clock.ElapsedMilliseconds+10;
                }
                System.Threading.Thread.Sleep(1);
            }
        } finally { timeEndPeriod(1); Close(); }
    }
}
"@
$form = [PadFlash]::new()
try { $form.Run($Slot,$Seconds,$SelfTest.IsPresent) } finally { $form.Dispose() }
