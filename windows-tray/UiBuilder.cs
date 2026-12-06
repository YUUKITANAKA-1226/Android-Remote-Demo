namespace PocketFit.Tray;

internal static class UiBuilder
{
    public static TableLayoutPanel CreatePanel(TableLayoutPanel page, string title)
    {
        var group = new GroupBox
        {
            Text = title,
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            Dock = DockStyle.Top,
            Padding = new Padding(12, 8, 12, 10),
            BackColor = Color.White,
            Margin = new Padding(0, 0, 0, 12)
        };
        var fields = new TableLayoutPanel { ColumnCount = 3, AutoSize = true, Dock = DockStyle.Top };
        fields.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        fields.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        fields.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        group.Controls.Add(fields);
        page.Controls.Add(group);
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
            Margin = new Padding(0, 4, 10, 4)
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
        var row = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = Padding.Empty };
        row.Controls.AddRange(children);
        return row;
    }

    public static TextBox ReadOnlyField() => new() { ReadOnly = true, Dock = DockStyle.Fill };

    public static Button NewButton(string text) => new()
    {
        Text = text,
        AutoSize = true,
        AutoSizeMode = AutoSizeMode.GrowAndShrink,
        Padding = new Padding(4, 1, 4, 1)
    };

    public static void SetText(Control control, string? value)
    {
        value ??= "";
        if (control.Text != value) control.Text = value;
    }
}
