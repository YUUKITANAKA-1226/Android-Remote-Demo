using PocketFit.Hosting;

namespace PocketFit.Tray;

internal static class TrayDialogs
{
    public static void ShowTrustedDevices(
        IWin32Window owner,
        Func<TrustedDevice[]> loadDevices,
        Func<TrustedDevice, IWin32Window, Task> forgetDeviceAsync)
    {
        using var dialog = new Form
        {
            Text = "登録済み端末",
            StartPosition = FormStartPosition.CenterParent,
            ClientSize = new Size(470, 290),
            MinimizeBox = false,
            ShowInTaskbar = false
        };
        var list = new ListBox { Dock = DockStyle.Fill, FormattingEnabled = true };
        list.Format += (_, e) =>
        {
            if (e.ListItem is TrustedDevice device) e.Value = $"{device.Name}  ·  {device.RegisteredAt:g} 登録";
        };
        var forget = UiBuilder.NewButton("選択した端末の登録を解除");
        var footer = new FlowLayoutPanel { Dock = DockStyle.Bottom, AutoSize = true };
        footer.Controls.Add(forget);
        dialog.Controls.Add(list);
        dialog.Controls.Add(footer);
        list.SelectedIndexChanged += (_, _) => forget.Enabled = list.SelectedItem != null;

        bool Reload()
        {
            try
            {
                list.DataSource = loadDevices();
            }
            catch (Exception error) when (error is IOException or UnauthorizedAccessException)
            {
                MessageBox.Show(dialog, error.Message, "登録済み端末", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return false;
            }
            forget.Enabled = list.SelectedItem != null;
            return true;
        }

        forget.Click += async (_, _) =>
        {
            if (list.SelectedItem is not TrustedDevice device) return;
            try
            {
                await forgetDeviceAsync(device, dialog);
                Reload();
            }
            catch (Exception error) when (error is IOException or UnauthorizedAccessException)
            {
                MessageBox.Show(dialog, error.Message, "登録解除", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        };
        if (Reload()) dialog.ShowDialog(owner);
    }

    public static void ShowLog(IWin32Window owner, string text)
    {
        using var dialog = new Form
        {
            Text = "Pocket Fit Remote ログ",
            StartPosition = FormStartPosition.CenterParent,
            ClientSize = new Size(650, 350),
            MinimizeBox = false,
            ShowInTaskbar = false
        };
        dialog.Controls.Add(new TextBox
        {
            Dock = DockStyle.Fill,
            Multiline = true,
            ReadOnly = true,
            ScrollBars = ScrollBars.Vertical,
            Text = text
        });
        dialog.ShowDialog(owner);
    }
}
