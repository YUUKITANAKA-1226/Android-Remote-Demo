using PocketFit.Hosting;

namespace PocketFit.Tray;

internal static class TrayDialogs
{
    public static void ShowTrustedDevices(
        IWin32Window owner,
        Func<TrustedDevice[]> loadDevices,
        Func<TrustedDevice, IWin32Window, Task> forgetDeviceAsync,
        Func<TrustedDevice, bool, IWin32Window, Task>? setRemoteAllowedAsync = null)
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
            if (e.ListItem is TrustedDevice device) e.Value =
                $"{device.Name}  ·  {device.RegisteredAt:g} 登録  ·  遠隔接続：{(device.RemoteAllowed ? "許可" : "不許可")}";
        };
        var forget = UiBuilder.NewButton("選択した端末の登録を解除");
        var toggleRemote = UiBuilder.NewButton("遠隔接続の許可を切替");
        var footer = new FlowLayoutPanel { Dock = DockStyle.Bottom, AutoSize = true };
        footer.Controls.Add(forget);
        if (setRemoteAllowedAsync != null) footer.Controls.Add(toggleRemote);
        dialog.Controls.Add(list);
        dialog.Controls.Add(footer);
        void RefreshButtons()
        {
            forget.Enabled = list.SelectedItem != null;
            toggleRemote.Enabled = list.SelectedItem != null;
            if (list.SelectedItem is TrustedDevice selected)
                toggleRemote.Text = selected.RemoteAllowed ? "遠隔接続を不許可にする" : "遠隔接続を許可する";
        }
        list.SelectedIndexChanged += (_, _) => RefreshButtons();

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
            RefreshButtons();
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
        toggleRemote.Click += async (_, _) =>
        {
            if (list.SelectedItem is not TrustedDevice device || setRemoteAllowedAsync == null) return;
            try
            {
                await setRemoteAllowedAsync(device, !device.RemoteAllowed, dialog);
                Reload();
            }
            catch (Exception error) when (error is IOException or UnauthorizedAccessException)
            {
                MessageBox.Show(dialog, error.Message, "遠隔接続の許可", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        };
        if (Reload()) dialog.ShowDialog(owner);
    }

    // インターネットモード（設計書 3.3）：遠隔接続用 6桁 PIN の入力。
    // 6桁の数字以外は受け付けない。キャンセル時は null を返す。
    public static string? ShowRemotePinInput(IWin32Window? owner, string title)
    {
        using var dialog = new Form
        {
            Text = title,
            StartPosition = FormStartPosition.CenterParent,
            ClientSize = new Size(360, 150),
            MinimizeBox = false,
            ShowInTaskbar = false,
            FormBorderStyle = FormBorderStyle.FixedDialog,
            MaximizeBox = false
        };
        var hint = new Label
        {
            AutoSize = true,
            MaximumSize = new Size(320, 0),
            Text = "外出先からの接続時に必要な 6桁の PIN です。LAN 接続には不要です。",
            Location = new Point(16, 14)
        };
        var field = new TextBox
        {
            Location = new Point(16, 52),
            Width = 180,
            MaxLength = 6,
            UseSystemPasswordChar = true
        };
        var error = new Label { AutoSize = true, ForeColor = Color.Red, Location = new Point(16, 82), Text = "" };
        var ok = UiBuilder.NewButton("設定", ButtonTone.Primary);
        ok.Location = new Point(200, 108);
        ok.DialogResult = DialogResult.None;
        var cancel = UiBuilder.NewButton("キャンセル");
        cancel.Location = new Point(272, 108);
        cancel.DialogResult = DialogResult.Cancel;
        dialog.Controls.Add(hint);
        dialog.Controls.Add(field);
        dialog.Controls.Add(error);
        dialog.Controls.Add(ok);
        dialog.Controls.Add(cancel);
        dialog.AcceptButton = ok;
        dialog.CancelButton = cancel;
        string? result = null;
        ok.Click += (_, _) =>
        {
            if (!RemoteAccessStore.IsSixDigitPin(field.Text.Trim()))
            {
                error.Text = "PIN は6桁の数字で入力してください。";
                return;
            }
            result = field.Text.Trim();
            dialog.DialogResult = DialogResult.OK;
            dialog.Close();
        };
        return dialog.ShowDialog(owner) == DialogResult.OK ? result : null;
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
