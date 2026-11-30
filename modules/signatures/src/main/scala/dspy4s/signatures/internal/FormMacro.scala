package dspy4s.signatures.internal

import scala.quoted.*
import MacroTypeSupport.{namedTupleParts, unnamedTupleParts}

/** The compile-time check of `Signature.withInputForm` and `Signature.withOutputForm` (docs/signatures/PROMPT_FORMS.md,
  * 7.5): the field exists and has the type of the form.
  */
private[signatures] object FormMacro:

  /** The wire name of the field `field` of the record type `R`, a case class, a named tuple or a tuple. `field` is the
    * name in the code. The code does not compile when `R` has no such field, when the field is transient, or when the
    * type of the field is not `A`. `role` names `R` in the compile errors, for example `inputs`.
    */
  inline def wireName[R, A](inline field: String, inline role: String): String =
    ${ wireNameImpl[R, A]('field, 'role) }

  private def wireNameImpl[R: Type, A: Type](field: Expr[String], role: Expr[String])(using Quotes): Expr[String] =
    import quotes.reflect.*
    val name                      = field.valueOrAbort
    val label                     = role.valueOrAbort
    val record                    = TypeRepr.of[R].dealias
    val form                      = TypeRepr.of[A]
    def show(t: TypeRepr): String = t.show(using Printer.TypeReprShortCode)
    // For each field: the name in the code, the type, and the wire name. A tuple has no other wire name.
    val fields: List[(String, TypeRepr, String)] = namedTupleParts(record).orElse(unnamedTupleParts(record)) match
      case Some(parts) => parts.map((n, t) => (n, t, n))
      case None        =>
        val symbol = record.typeSymbol
        if !symbol.flags.is(Flags.Case) then
          report.errorAndAbort(
            s"The $label ${show(record)} are not a case class or a named tuple, so a form cannot name a field of them"
          )
        symbol.caseFields.map { f =>
          if f.name == name && MacroSignatureSupport.isTransient(f) then
            report.errorAndAbort(s"The field $name of the $label is transient, so the prompt does not show it")
          (f.name, record.memberType(f), MacroSignatureSupport.wireFieldName(record, f))
        }
    fields.find(_._1 == name) match
      case None => report.errorAndAbort(
          s"The $label ${show(record)} have no field $name. The fields are: ${fields.map(_._1).mkString(", ")}"
        )
      case Some((_, tpe, wire)) =>
        if !(tpe =:= form) then
          report.errorAndAbort(s"The field $name of the $label has the type ${show(tpe)}, not ${show(form)}")
        Expr(wire)
