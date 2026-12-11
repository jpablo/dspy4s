package dspy4s.lm.providers

import dspy4s.core.contracts.DspyError
import dspy4s.core.contracts.RuntimeContext
import dspy4s.lm.contracts.ContentPart
import dspy4s.lm.contracts.ForwardingLanguageModel
import dspy4s.lm.contracts.LanguageModel
import dspy4s.lm.contracts.LmCapabilities
import dspy4s.lm.contracts.LmMode
import dspy4s.lm.contracts.LmRequest
import dspy4s.lm.contracts.LmResponse
import dspy4s.lm.contracts.Message
import dspy4s.lm.contracts.MessageRole
import munit.FunSuite

/** The Chat wire form of an image part (CODE_HARNESS_DESIGN.md 9, choice 24). The OpenAI chat API takes an image as
  * `{"type": "image_url", "image_url": {"url": ...}}`, and it refuses an image in the key `text`.
  */
class ChatWireImageSuite extends FunSuite:

  private def content(parts: ContentPart*): String =
    val body =
      ChatWire.request(LmRequest(model = "m", messages = Vector(Message(MessageRole.User, parts = parts.toVector))))
    DynamicJson.encode(body)

  test("Chat wire: an image part has the OpenAI chat form, with its URL in image_url") {
    val json = content(
      ContentPart(kind = "text", payload = "Describe."),
      ContentPart(kind = "image_url", payload = "data:image/png;base64,FAKE")
    )
    assertEquals(
      json,
      """{"model":"m","messages":[{"role":"user","content":[{"type":"text","text":"Describe."},""" +
        """{"type":"image_url","image_url":{"url":"data:image/png;base64,FAKE"}}]}]}"""
    )
  }

  test("Chat wire: the detail of an image part goes into image_url, and a part of another kind keeps its form") {
    val json = content(
      ContentPart(kind = "image_url", payload = "https://x/dog.png", metadata = Map("detail" -> "low")),
      ContentPart(kind = "input_audio", payload = "abc", metadata = Map("format" -> "wav"))
    )
    assertEquals(
      json,
      """{"model":"m","messages":[{"role":"user","content":[""" +
        """{"type":"image_url","image_url":{"url":"https://x/dog.png","detail":"low"}},""" +
        """{"type":"input_audio","text":"abc","metadata":{"format":"wav"}}]}]}"""
    )
  }

  test("Responses wire: an image part stays input_image, so the Chat form does not reach it") {
    val body = ResponsesWire.request(
      LmRequest(
        model = "m",
        messages = Vector(Message(
          MessageRole.User,
          parts = Vector(ContentPart(kind = "image_url", payload = "data:image/png;base64,FAKE"))
        ))
      )
    )
    val json = DynamicJson.encode(body)
    assert(json.contains("""{"type":"input_image","image_url":"data:image/png;base64,FAKE"}"""), json)
  }

  test(
    "Capabilities: the official OpenAI address declares image input, another address does not, and a wrapper forwards it"
  ) {
    assert(LmCapabilities.forBaseUrl("https://api.openai.com/v1").imageInput)
    assert(!LmCapabilities.forBaseUrl("https://api.deepseek.com").imageInput)
    assert(!LmCapabilities.none.imageInput)
    val official = OpenAiLanguageModel("m", client = OpenAiClient(apiKey = "FAKE-KEY"))
    val other    = OpenAiLanguageModel("m", client = OpenAiClient(apiKey = "FAKE-KEY", baseUrl = "http://fake.invalid/v1"))
    assert(official.supportsImageInput)
    assert(!other.supportsImageInput)
    assert(other.copy(capabilities = Some(LmCapabilities(imageInput = true))).supportsImageInput)
    assert(!official.copy(capabilities = Some(LmCapabilities.openAi.copy(imageInput = false))).supportsImageInput)
    def wrapped(inner: LanguageModel) =
      new ForwardingLanguageModel:
        def delegate: LanguageModel                                                       = inner
        def id: String                                                                    = inner.id
        def mode: LmMode                                                                  = inner.mode
        def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] = inner.call(request)
    assert(wrapped(official).supportsImageInput)
    assert(!wrapped(other).supportsImageInput)
  }
