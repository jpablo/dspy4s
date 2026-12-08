package dspy4s.harness.inspect

import dspy4s.harness.guest.StrategyName

import Html.escape

private[inspect] object ConfigFields:
  def option(value: String, label: String, selected: Boolean): String =
    val select = if selected then " selected" else ""
    s"""<option value="${escape(value)}"$select>${escape(label)}</option>"""

  def number(
      key    : String,
      label  : String,
      value  : Option[Int | Long],
      builtin: String,
      min    : Int,
      max    : Long
  ): String =
    s"""<label>$label<input type="number" min="$min" max="$max" step="1" name="$key" """ +
      s"""value="${value.mkString}" placeholder="$builtin"></label>"""

  def strategyLabel(strategy: StrategyName): String =
    strategy match
      case StrategyName.MemoryTree    => "Memory tree"
      case StrategyName.Window        => "Recent turns"
      case StrategyName.PrefixSummary => "Recent turns and one summary"

  def form(action: String, token: String, revision: String): String =
    s"""<form class="config-form" method="post" action="${escape(action)}">""" +
      hidden("csrf", token) + hidden("revision", revision)

  def hidden(key: String, value: String): String =
    s"""<input type="hidden" name="$key" value="${escape(value)}">"""

  def input(
      key        : String,
      label      : String,
      kind       : String = "text",
      placeholder: String = "",
      attributes : String
  ): String =
    s"""<label>$label<input name="$key" type="$kind" placeholder="${escape(
        placeholder
      )}" $attributes></label>"""

  def textarea(key: String, label: String, value: String, rows: Int): String =
    s"""<label class="config-text">$label<textarea name="$key" rows="$rows" spellcheck="false">
${escape(value)}</textarea></label>"""

  def select(key: String, label: String, options: String): String =
    s"""<label>$label<select name="$key">$options</select></label>"""

  def fields(items: String*): String =
    items.mkString("""<div class="config-fields">""", "", "</div>")

  def toggle(key: String, label: String, checked: Boolean): String =
    val attr = if checked then " checked" else ""
    s"""<label class="config-toggle"><input type="checkbox" name="$key"$attr> $label</label>"""

  def save(label: String): String =
    s"""<button class="config-save" type="submit">$label</button></form>"""

  def factList(items: Vector[(String, String)]): String =
    items.map((name, value) => s"<dt>${escape(name)}</dt><dd>${escape(value)}</dd>")
      .mkString("<dl class=\"config-facts\">", "", "</dl>")

  def code(text: String): String = s"<code>${escape(text)}</code>"

  def panel(title: String, body: String): String =
    s"""<section class="config-panel"><h2>$title</h2>$body</section>"""
