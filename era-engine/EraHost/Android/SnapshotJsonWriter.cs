using MinorShift.Emuera.Output;
using System.Buffers;
using System.Text;
using System.Text.Json;

namespace Mistbell.Era.Host;

internal static class SnapshotJsonWriter
{
    public static string SerializeEnvelope(DisplaySnapshot snapshot)
    {
        var buffer = new ArrayBufferWriter<byte>(8192);
        using var w = new Utf8JsonWriter(buffer);
        w.WriteStartObject();
        w.WriteString("type", "snapshot");
        w.WritePropertyName("payload");
        WriteSnapshot(w, snapshot);
        w.WriteEndObject();
        w.Flush();
        return Encoding.UTF8.GetString(buffer.WrittenSpan);
    }

    private static void WriteSnapshot(Utf8JsonWriter w, DisplaySnapshot s)
    {
        w.WriteStartObject();
        w.WriteNumber("protocolVersion", s.protocolVersion);
        w.WriteNumber("generation", s.generation);
        w.WriteNumber("revision", s.revision);
        if (s.bgColor != null)
            w.WriteString("bgColor", s.bgColor);

        w.WritePropertyName("awaiting");
        WriteAwaitInfo(w, s.awaiting);

        w.WritePropertyName("lines");
        w.WriteStartArray();
        foreach (var line in s.lines)
            WriteLine(w, line);
        w.WriteEndArray();

        if (s.bgImages != null)
        {
            w.WritePropertyName("bgImages");
            w.WriteStartArray();
            foreach (var bg in s.bgImages)
            {
                w.WriteStartObject();
                w.WriteString("src", bg.src);
                w.WriteNumber("depth", bg.depth);
                w.WriteNumber("opacity", bg.opacity);
                w.WriteEndObject();
            }
            w.WriteEndArray();
        }

        w.WriteEndObject();
    }

    private static void WriteAwaitInfo(Utf8JsonWriter w, AwaitInfo a)
    {
        w.WriteStartObject();
        if (a.input != null)
        {
            w.WritePropertyName("input");
            w.WriteStartObject();
            w.WriteString("type", a.input.type);
            w.WriteEndObject();
        }
        if (a.wait != null)
        {
            w.WritePropertyName("wait");
            w.WriteStartObject();
            w.WriteNumber("durationMs", a.wait.durationMs);
            if (a.wait.displayTime == true)
                w.WriteBoolean("displayTime", true);
            if (a.wait.timeUpMessage != null)
                w.WriteString("timeUpMessage", a.wait.timeUpMessage);
            if (a.wait.timedOut == true)
                w.WriteBoolean("timedOut", true);
            w.WriteEndObject();
        }
        if (a.ended != null)
        {
            w.WritePropertyName("ended");
            w.WriteStartObject();
            w.WriteString("terminal", a.ended.terminal);
            w.WriteEndObject();
        }
        w.WriteEndObject();
    }

    private static void WriteLine(Utf8JsonWriter w, DisplayLine line)
    {
        w.WriteStartObject();
        if (line.align != null)
            w.WriteString("align", line.align);
        w.WriteBoolean("isLineEnd", line.isLineEnd);
        w.WritePropertyName("entries");
        w.WriteStartArray();
        foreach (var entry in line.entries)
        {
            w.WriteStartObject();
            if (entry.button != null)
            {
                w.WritePropertyName("button");
                WriteButton(w, entry.button);
            }
            w.WritePropertyName("segments");
            w.WriteStartArray();
            foreach (var seg in entry.segments)
                WriteSegment(w, seg);
            w.WriteEndArray();
            w.WriteEndObject();
        }
        w.WriteEndArray();
        w.WriteEndObject();
    }

    private static void WriteButton(Utf8JsonWriter w, ButtonRef b)
    {
        w.WriteStartObject();
        w.WritePropertyName("value");
        switch (b.value)
        {
            case long l:
                w.WriteNumberValue(l);
                break;
            case int i:
                w.WriteNumberValue(i);
                break;
            case string str:
                w.WriteStringValue(str);
                break;
            default:
                w.WriteStringValue(b.value?.ToString() ?? string.Empty);
                break;
        }
        w.WriteBoolean("isInteger", b.isInteger);
        w.WriteNumber("generation", b.generation);
        if (b.col.HasValue)
            w.WriteNumber("col", b.col.Value);
        if (b.width.HasValue)
            w.WriteNumber("width", b.width.Value);
        w.WriteEndObject();
    }

    private static void WriteSegment(Utf8JsonWriter w, PrintSegment seg)
    {
        w.WriteStartObject();
        w.WriteString("text", seg.text);
        if (seg.color != null)
            w.WriteString("color", seg.color);
        if (seg.bold == true)
            w.WriteBoolean("bold", true);
        if (seg.italic == true)
            w.WriteBoolean("italic", true);
        if (seg.underline == true)
            w.WriteBoolean("underline", true);
        if (seg.strikeout == true)
            w.WriteBoolean("strikeout", true);
        if (seg.fontname != null)
            w.WriteString("fontname", seg.fontname);
        if (seg.image != null)
        {
            w.WritePropertyName("image");
            w.WriteStartObject();
            w.WriteString("src", seg.image.src);
            if (seg.image.srcb != null)
                w.WriteString("srcb", seg.image.srcb);
            if (seg.image.srcm != null)
                w.WriteString("srcm", seg.image.srcm);
            w.WriteNumber("width", seg.image.width);
            w.WriteNumber("height", seg.image.height);
            w.WriteNumber("ypos", seg.image.ypos);
            if (seg.image.crop != null)
            {
                w.WritePropertyName("crop");
                w.WriteStartObject();
                w.WriteNumber("x", seg.image.crop.x);
                w.WriteNumber("y", seg.image.crop.y);
                w.WriteNumber("imgWidth", seg.image.crop.imgWidth);
                w.WriteNumber("imgHeight", seg.image.crop.imgHeight);
                w.WriteEndObject();
            }
            w.WriteEndObject();
        }
        if (seg.shape != null)
        {
            w.WritePropertyName("shape");
            w.WriteStartObject();
            w.WriteString("type", seg.shape.type);
            w.WriteNumber("x", seg.shape.x);
            w.WriteNumber("y", seg.shape.y);
            w.WriteNumber("width", seg.shape.width);
            w.WriteNumber("height", seg.shape.height);
            w.WriteString("color", seg.shape.color);
            w.WriteEndObject();
        }
        w.WriteEndObject();
    }
}
