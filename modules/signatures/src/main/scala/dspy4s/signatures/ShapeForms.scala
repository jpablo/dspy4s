package dspy4s.signatures

import dspy4s.core.prompt.{FieldForm, InputType, OutputType}

import scala.compiletime.{constValue, erasedValue, error, summonFrom}
import scala.deriving.Mirror

/** The search of the prompt forms of a shape (docs/signatures/PROMPT_FORMS.md, 7.5).
  *
  * Each function is `inline`. So the search for the form of the type of each field happens where the signature is
  * derived, with the normal rules of givens: a given in the companion of the type, an import, or a given in scope. A
  * given in scope can thus give a second form of a type (E7).
  *
  * The forms have the name in the code of each field. The shape keys its view by the wire names
  * ([[ZioSchemaCodec.derivedWithForms]]). The codec of a form is the canonical schema of the type of its field. The
  * record of a canonical shape holds each field with the same structure, so the form and the record agree on the value.
  */
object ShapeForms:

  /** The form of an input field of type `A` with the input type `t`. */
  inline def input[A](t: InputType[A]): FieldForm =
    FieldForm.input(t)(ZioSchemaCodec.valueDecoder[A](using Shape.canonicalSchema[A]))

  /** The form of an output field of type `A` with the output type `t`. */
  inline def output[A](t: OutputType[A]): FieldForm =
    val schema = Shape.canonicalSchema[A]
    FieldForm.output(t)(ZioSchemaCodec.valueDecoder[A](using schema), ZioSchemaCodec.valueEncoder[A](using schema))

  /** The forms of the fields of the product `A` as inputs: each field whose type has an `InputType` (an `OutputType` is
    * one too). Empty for a type that is not a product.
    */
  inline def inputs[A]: Vector[(String, FieldForm)] =
    summonFrom {
      case m: Mirror.ProductOf[A] => inputsOf[m.MirroredElemLabels, m.MirroredElemTypes]
      case _                      => Vector.empty
    }

  /** The forms of the fields of the product `A` as outputs: each field whose type has an `OutputType`. A field whose
    * type has an `InputType` and no `OutputType` is a compile error. Empty for a type that is not a product.
    */
  inline def outputs[A]: Vector[(String, FieldForm)] =
    summonFrom {
      case m: Mirror.ProductOf[A] => outputsOf[m.MirroredElemLabels, m.MirroredElemTypes]
      case _                      => Vector.empty
    }

  private inline def inputsOf[Labels <: Tuple, Types <: Tuple]: Vector[(String, FieldForm)] =
    inline erasedValue[(Labels, Types)] match
      case _: (label *: labels, t *: types) => inputOf[label, t](inputsOf[labels, types])
      case _                                => Vector.empty

  private inline def outputsOf[Labels <: Tuple, Types <: Tuple]: Vector[(String, FieldForm)] =
    inline erasedValue[(Labels, Types)] match
      case _: (label *: labels, t *: types) => outputOf[label, t](outputsOf[labels, types])
      case _                                => Vector.empty

  /** `rest` with the form of the input field `L` of type `A` first, when `A` has an `InputType`. */
  private inline def inputOf[L, A](rest: Vector[(String, FieldForm)]): Vector[(String, FieldForm)] =
    summonFrom {
      case form: InputType[A] => (constValue[L & String] -> input(form)) +: rest
      case _                  => rest
    }

  /** `rest` with the form of the output field `L` of type `A` first, when `A` has an `OutputType`. */
  private inline def outputOf[L, A](rest: Vector[(String, FieldForm)]): Vector[(String, FieldForm)] =
    summonFrom {
      case form: OutputType[A] => (constValue[L & String] -> output(form)) +: rest
      case _: InputType[A]     => error(
          "The output field " + constValue[L & String] + " has a type with an InputType and no OutputType. An " +
            "output needs an OutputType, because the reply gives its value."
        )
      case _ => rest
    }
