package dspy4s.harness.cli

import dspy4s.harness.kernel.GuardRule
import org.jline.terminal.Terminal

/** The picker for /allow when one of several pending calls is a host command. It starts on Cancel. */
private[cli] object ApprovalPicker:
  def run(terminal: Terminal, color: Boolean, calls: Vector[(Long, GuardRule)]): Option[(Long, GuardRule)] =
    val choices = None +: calls.map(Some(_))
    val labels  = "Cancel" +: calls.map { (number, rule) =>
      s"$number. ${callText(rule)}"
    }
    Picker.session(
      terminal,
      color,
      _ => Pick(),
      (pick, key, window) =>
        key match
          case PickKey.Typed(_) | PickKey.Backspace => PickNext.Stay(pick)
          case _                                    => Picker.stepOver(pick, key, choices, window),
      (pick, width, window, glyphs) =>
        val head = Row.of("Approve one call", Tone.Accent)
        val keys = Row.of("Up/Down to move. Enter approves once. Esc cancels.", Tone.Dim)
        val rows = labels.slice(pick.top, pick.top + window).zipWithIndex.map { (label, i) =>
          if pick.top + i == pick.at then Row.of(s"${glyphs.prompt} $label", Tone.Accent)
          else Row.of(s"  $label")
        }
        (head +: keys +: rows).map(Picker.fit(_, width - 1, glyphs))
    ).flatten
