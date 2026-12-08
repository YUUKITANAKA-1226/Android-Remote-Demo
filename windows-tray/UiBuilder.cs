namespace PocketFit.Tray;

internal enum ButtonTone { Secondary, Primary, Danger }

internal static class UiBuilder
{
    public static readonly Color CanvasBg = Color.FromArgb(244, 246, 250);
    public static readonly Color CardBg = Color.White;
    public static readonly Color CardBorder = Color.FromArgb(220, 226, 235);
    public static readonly Color HeaderBg = Color.FromArgb(255, 255, 255);
    public static readonly Color BannerBg = Color.FromArgb(232, 244, 255);
    public static readonly Color BannerBorder = Color.FromArgb(90, 165, 232);
    public static readonly Color InkPrimary = Color.FromArgb(24, 38, 56);
    public static readonly Color InkMuted = Color.FromArgb(92, 108, 126);
    public static readonly Color Accent = Color.FromArgb(20, 108, 194);
    public static readonly Color AccentText = Color.White;
    public static readonly Color SuccessBg = Color.FromArgb(224, 245, 233);
    public static readonly Color SuccessFg = Color.FromArgb(18, 112, 58);
    public static readonly Color InfoBg = Color.FromArgb(225, 240, 255);
    public static readonly Color InfoFg = Color.FromArgb(16, 94, 168);
    public static readonly Color WarningBg = Color.FromArgb(255, 243, 219);
    public static readonly Color WarningFg = Color.FromArgb(162, 92, 0);
    public static readonly Color NeutralBg = Color.FromArgb(232, 236, 242);
    public static readonly Color NeutralFg = Color.FromArgb(84, 96, 112);

    public static TabPage CreateTabPage(string title, out TableLayoutPanel page)
    {
        var tab = new TabPage(title)
        {
            BackColor = CanvasBg,
            Padding = new Padding(0),
            AutoScroll = true
        };
        page = new TableLayoutPanel
        {
            ColumnCount = 1,
            Dock = DockStyle.Top,
            AutoSize = true,
            Padding = new Padding(14, 12, 14, 12),
            BackColor = CanvasBg
        };
        page.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        tab.Controls.Add(page);
        return tab;
    }

    public static TableLayoutPanel CreatePanel(TableLayoutPanel page, string title)
    {
        var outer = new Panel
        {
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            Dock = DockStyle.Top,
            BackColor = CardBg,
            Padding = new Padding(14, 10, 14, 12),
            Margin = new Padding(0, 0, 0, 10)
        };
        outer.Paint += (_, e) =>
        {
            using var pen = new Pen(CardBorder);
            e.Graphics.DrawRectangle(pen, 0, 0, outer.Width - 1, outer.Height - 1);
        };

        var stack = new TableLayoutPanel
        {
            ColumnCount = 1,
            AutoSize = true,
            Dock = DockStyle.Top,
            BackColor = CardBg,
            Margin = Padding.Empty
        };
        stack.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));

        if (!string.IsNullOrEmpty(title))
        {
            var heading = new Label
            {
                Text = title,
                AutoSize = true,
                Font = new Font((SystemFonts.MessageBoxFont ?? Control.DefaultFont).FontFamily, 9.5f, FontStyle.Bold),
                ForeColor = InkPrimary,
                Margin = new Padding(0, 0, 0, 8)
            };
            stack.Controls.Add(heading, 0, 0);
        }

        var fields = new TableLayoutPanel
        {
            ColumnCount = 3,
            AutoSize = true,
            Dock = DockStyle.Top,
            BackColor = CardBg,
            Margin = Padding.Empty
        };
        fields.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        fields.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        fields.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        stack.Controls.Add(fields, 0, string.IsNullOrEmpty(title) ? 0 : 1);

        outer.Controls.Add(stack);
        page.Controls.Add(outer);
        return fields;
    }

    public static Label AddField(TableLayoutPanel table, string text, Control field, Control? action = null)
    {
        int row = table.RowCount++;
        var label = new Label
        {
            Text = text,
            AutoSize = true,
            Anchor = AnchorStyles.Left,
            ForeColor = InkMuted,
            Margin = new Padding(0, 5, 12, 5)
        };
        table.Controls.Add(label, 0, row);
        field.AccessibleName = text;
        table.Controls.Add(field, 1, row);
        if (action != null) table.Controls.Add(action, 2, row);
        else table.SetColumnSpan(field, 2);
        return label;
    }

    public static void AddWide(TableLayoutPanel table, Control control)
    {
        table.Controls.Add(control, 0, table.RowCount++);
        table.SetColumnSpan(control, 3);
    }

    public static FlowLayoutPanel Row(params Control[] children)
    {
        var row = new FlowLayoutPanel
        {
            AutoSize = true,
            WrapContents = false,
            Margin = new Padding(0, 2, 0, 2),
            BackColor = Color.Transparent
        };
        row.Controls.AddRange(children);
        return row;
    }

    public static TextBox ReadOnlyField() => new()
    {
        ReadOnly = true,
        Dock = DockStyle.Fill,
        BackColor = Color.FromArgb(248, 250, 252),
        BorderStyle = BorderStyle.FixedSingle
    };

    public static Label CreateBadge(string text) => new()
    {
        Text = text,
        AutoSize = true,
        Font = new Font((SystemFonts.MessageBoxFont ?? Control.DefaultFont).FontFamily, 8.5f, FontStyle.Bold),
        Padding = new Padding(8, 3, 8, 3),
        Margin = new Padding(6, 4, 0, 2),
        BackColor = NeutralBg,
        ForeColor = NeutralFg
    };

    public static void SetBadge(Label badge, string text, Color bg, Color fg)
    {
        if (badge.Text != text) badge.Text = text;
        if (badge.BackColor != bg) badge.BackColor = bg;
        if (badge.ForeColor != fg) badge.ForeColor = fg;
    }

    public static Button NewButton(string text, ButtonTone tone = ButtonTone.Secondary)
    {
        var btn = new Button
        {
            Text = text,
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            FlatStyle = FlatStyle.Flat,
            Padding = new Padding(8, 3, 8, 3),
            Margin = new Padding(0, 2, 6, 2),
            Cursor = Cursors.Hand
        };
        ApplyTone(btn, tone);
        return btn;
    }

    public static void ApplyTone(Button btn, ButtonTone tone)
    {
        switch (tone)
        {
            case ButtonTone.Primary:
                btn.BackColor = Accent;
                btn.ForeColor = AccentText;
                btn.FlatAppearance.BorderSize = 1;
                btn.FlatAppearance.BorderColor = Accent;
                btn.FlatAppearance.MouseOverBackColor = Color.FromArgb(16, 92, 168);
                break;
            case ButtonTone.Danger:
                btn.BackColor = Color.FromArgb(253, 236, 236);
                btn.ForeColor = Color.FromArgb(172, 36, 36);
                btn.FlatAppearance.BorderSize = 1;
                btn.FlatAppearance.BorderColor = Color.FromArgb(232, 174, 174);
                btn.FlatAppearance.MouseOverBackColor = Color.FromArgb(249, 218, 218);
                break;
            default:
                btn.BackColor = Color.White;
                btn.ForeColor = InkPrimary;
                btn.FlatAppearance.BorderSize = 1;
                btn.FlatAppearance.BorderColor = Color.FromArgb(198, 206, 218);
                btn.FlatAppearance.MouseOverBackColor = Color.FromArgb(240, 244, 249);
                break;
        }
    }

    public static void SetText(Control control, string? value)
    {
        value ??= "";
        if (control.Text != value) control.Text = value;
    }
}
