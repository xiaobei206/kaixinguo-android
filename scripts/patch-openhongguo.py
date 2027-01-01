#!/usr/bin/env python3
"""Apply Kaixinguo's Android diagnostics extension to compatible openhongguo source.

The original upstream repository remains untouched. CI checks out the configured
SDK fork/ref, applies this audited patch, runs Go/Kotlin tests, and builds the
AAR embedded in the Android release APKs. Patch targets are guarded so source
layout drift fails visibly instead of silently producing a partial patch.
"""
from pathlib import Path
import subprocess
import sys

ROOT = Path(sys.argv[1]).resolve()

def replace_once(path: str, old: str, new: str) -> None:
    file = ROOT / path
    source = file.read_text(encoding="utf-8")
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"{path}: expected exactly one patch target, found {count}")
    file.write_text(source.replace(old, new, 1), encoding="utf-8")

def write_once(path: str, content: str) -> None:
    file = ROOT / path
    if file.exists():
        if file.read_text(encoding="utf-8") != content:
            raise SystemExit(f"{path}: refusing to overwrite unexpected existing test file")
        return
    file.parent.mkdir(parents=True, exist_ok=True)
    file.write_text(content, encoding="utf-8")

def replace_if_present_once(path: str, old: str, new: str) -> None:
    """Apply a fixture-only compatibility tweak when older SDK text still exists."""
    file = ROOT / path
    source = file.read_text(encoding="utf-8")
    count = source.count(old)
    if count == 0:
        return  # Newer upstream already carries the fixture detail.
    if count != 1:
        raise SystemExit(f"{path}: expected zero or one optional patch target, found {count}")
    file.write_text(source.replace(old, new, 1), encoding="utf-8")


replace_once(
    "sdk/errors.go",
    """type APIError struct {
	// HTTPStatus 是响应状态码。
	HTTPStatus int
	// Code 是规范化的失败分类码（如 auth_required / rate_limited）；
	// 未分类的 HTTP 状态失败会将其留空。
	Code    string
	Message string
}""",
    """type APIError struct {
	// HTTPStatus 是响应状态码。
	HTTPStatus int
	// Code 是服务器响应中的业务码原文，保留字符串形式。
	Code string
	Name string
	Message string
	Method string
	Path string
	ResponseBytes int
	DecodedResponseBytes int
	ContentType string
	ContentEncoding string
}""",
)

replace_once(
    "sdk/errors.go",
    """func (e *APIError) Error() string {
	if e == nil {
		return "openhongguo: API error"
	}
	return fmt.Sprintf("openhongguo: API error (HTTP %d, code %s)", e.HTTPStatus, e.Code)
}""",
    """func (e *APIError) Error() string {
	if e == nil {
		return "openhongguo: API error"
	}
	// Preserve the CLI's established user-facing wording. Structured server
	// details are carried separately through the Android binding.
	if protocol.AuthCode(e.Code, e.Message) {
		return "openhongguo: authentication required (auth_required)"
	}
	switch e.HTTPStatus {
	case 401, 403:
		return "openhongguo: authentication required (auth_required)"
	case 429:
		return "openhongguo: rate limited"
	}
	if e.Message != "" {
		return fmt.Sprintf("openhongguo: %s (HTTP %d, code %s)", e.Message, e.HTTPStatus, e.Code)
	}
	return fmt.Sprintf("openhongguo: API error (HTTP %d, code %s)", e.HTTPStatus, e.Code)
}""",
)

replace_once(
    "sdk/errors.go",
    """type CodeError struct {
	// Code 是响应体中的业务码，服务端只给出消息时为 0；
	// Name 是已知的业务码符号名。
	Code    int
	Name    string
	Message string
	// Kind 是该业务码对返回它的接口而言的含义。
	Kind protocol.ErrorKind
	// HTTPStatus 是服务端响应状态码。Path 预留给调用方描述出错的端点；
	// 当前客户端不会在这里填充 Path。
	HTTPStatus int
	Path       string
}""",
    """type CodeError struct {
	// Code 是便于分类的数值业务码；RawCode 保留服务器返回的原始字符串。
	Code int
	RawCode string
	// Name 是已知的业务码符号名。
	Name string
	Message string
	// Kind 是该业务码对返回它的接口而言的含义。
	Kind protocol.ErrorKind
	HTTPStatus int
	Method string
	Path string
	ResponseBytes int
	DecodedResponseBytes int
	ContentType string
	ContentEncoding string
}""",
)

replace_once(
    "sdk/errors.go",
    """	name := e.Name
	if name == "" {
		name = e.Kind.String()
	}
	return fmt.Sprintf("openhongguo: %s (code %d, %s)", e.Message, e.Code, name)
}""",
    """	name := e.Name
	if name == "" {
		name = e.Kind.String()
	}
	code := e.RawCode
	if code == "" {
		code = fmt.Sprint(e.Code)
	}
	return fmt.Sprintf("openhongguo: %s (code %s, %s)", e.Message, code, name)
}""",
)

replace_once(
    "sdk/errors.go",
    "// CodeError 表示一次携带业务码的服务端失败。",
    """// AnonymousResponseError 表示服务端返回了成功 HTTP 状态，但响应体为空。
// Is keeps the existing ErrAnonymousLimited matching and automatic device recovery.
type AnonymousResponseError struct {
	HTTPStatus int
	Method string
	Path string
	ResponseBytes int
	DecodedResponseBytes int
	ContentType string
	ContentEncoding string
}

func (e *AnonymousResponseError) Error() string {
	return "openhongguo: anonymous response was empty"
}

func (e *AnonymousResponseError) Is(target error) bool {
	return target == ErrAnonymousLimited
}

// CodeError 表示一次携带业务码的服务端失败。""",
)

replace_once(
    "sdk/client.go",
    "raw, err := readAnonymous(resp)",
    "raw, err := readAnonymous(resp, method, req.URL)",
)

replace_once(
    "sdk/client.go",
    """func statusOf(resp *Response) int {
	if resp == nil {
		return 0
	}
	return resp.StatusCode
}

func readAnonymous(resp *Response) ([]byte, error) {
	if resp == nil {
		return nil, fmt.Errorf("%w: nil response", ErrTransport)
	}
	switch resp.StatusCode {
	case 401, 403:
		return nil, &APIError{HTTPStatus: resp.StatusCode, Code: "auth_required", Message: "HTTP request failed"}
	case 429:
		return nil, &APIError{HTTPStatus: resp.StatusCode, Code: "rate_limited", Message: "HTTP request failed"}
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, &APIError{HTTPStatus: resp.StatusCode, Message: "HTTP request failed"}
	}
	body, err := decodeBody(resp)
	if err != nil {
		return nil, err
	}
	if len(bytes.TrimSpace(body)) == 0 {
		return nil, ErrAnonymousLimited
	}
	if code, message, ok := protocol.BusinessCode(body); ok && code != "0" {
		n, convErr := strconv.Atoi(code)
		if convErr != nil {
			if protocol.AuthCode(code, message) {
				return nil, &APIError{HTTPStatus: resp.StatusCode, Code: "auth_required", Message: "HTTP request failed"}
			}
			return nil, &CodeError{Message: message, Kind: protocol.Classify(0, message), HTTPStatus: resp.StatusCode}
		}
		kind := protocol.Classify(n, message)
		return nil, &CodeError{
			Code: n, Name: protocol.CodeName(n), Message: message, Kind: kind, HTTPStatus: resp.StatusCode,
		}
	}
	if status := protocol.BaseStatus(body); protocol.DeviceRejected(status) {
		return nil, &CodeError{Code: status, Name: "DEVICE_REJECTED", Kind: protocol.KindDeviceRejected, HTTPStatus: resp.StatusCode}
	}
	return body, nil
}""",
    """func statusOf(resp *Response) int {
	if resp == nil {
		return 0
	}
	return resp.StatusCode
}

func responseHeader(resp *Response, name string) string {
	if resp == nil {
		return ""
	}
	for key, value := range resp.Headers {
		if strings.EqualFold(key, name) {
			return value
		}
	}
	return ""
}

// requestPath keeps only host and path. Query parameters contain anonymous
// device identifiers, tickets and signed playback material, so never expose them.
func requestPath(rawURL string) string {
	u, err := url.Parse(rawURL)
	if err != nil || u.Host == "" {
		return ""
	}
	path := u.EscapedPath()
	if path == "" {
		path = "/"
	}
	return u.Host + path
}

func readAnonymous(resp *Response, request ...string) ([]byte, error) {
	if resp == nil {
		return nil, fmt.Errorf("%w: nil response", ErrTransport)
	}
	method, rawURL := "GET", "https://example.invalid/"
	if len(request) > 0 {
		method = request[0]
	}
	if len(request) > 1 {
		rawURL = request[1]
	}
	status := resp.StatusCode
	body, err := decodeBody(resp)
	if err != nil {
		// A malformed/truncated compressed error body must not hide HTTP classification.
		if status < 200 || status >= 300 {
			return nil, &APIError{
				HTTPStatus: status, Message: "HTTP request failed",
				Method: method, Path: requestPath(rawURL), ResponseBytes: len(resp.Body),
				ContentType: responseHeader(resp, "Content-Type"),
				ContentEncoding: responseHeader(resp, "Content-Encoding"),
			}
		}
		return nil, err
	}
	rawCode, serverMessage, hasBusinessCode := protocol.BusinessCode(body)
	serverName := ""
	if n, convErr := strconv.Atoi(rawCode); convErr == nil {
		serverName = protocol.CodeName(n)
	}
	meta := struct {
		method string
		path string
		responseBytes int
		decodedResponseBytes int
		contentType string
		contentEncoding string
	}{
		method: method,
		path: requestPath(rawURL),
		responseBytes: len(resp.Body),
		decodedResponseBytes: len(body),
		contentType: responseHeader(resp, "Content-Type"),
		contentEncoding: responseHeader(resp, "Content-Encoding"),
	}

	// Keep the HTTP layer distinct from the API business code. APIError.Is
	// still maps 401/403/429 to the existing SDK sentinel errors.
	if status < 200 || status >= 300 {
		return nil, &APIError{
			HTTPStatus: status, Code: rawCode, Name: serverName, Message: serverMessage,
			Method: meta.method, Path: meta.path, ResponseBytes: meta.responseBytes,
			DecodedResponseBytes: meta.decodedResponseBytes, ContentType: meta.contentType,
			ContentEncoding: meta.contentEncoding,
		}
	}
	if len(bytes.TrimSpace(body)) == 0 {
		return nil, &AnonymousResponseError{
			HTTPStatus: status, Method: meta.method, Path: meta.path,
			ResponseBytes: meta.responseBytes, DecodedResponseBytes: meta.decodedResponseBytes,
			ContentType: meta.contentType, ContentEncoding: meta.contentEncoding,
		}
	}
	if hasBusinessCode && rawCode != "0" {
		n, convErr := strconv.Atoi(rawCode)
		if convErr != nil && protocol.AuthCode(rawCode, serverMessage) {
			return nil, &APIError{
				HTTPStatus: status, Code: rawCode, Name: serverName, Message: serverMessage,
				Method: meta.method, Path: meta.path, ResponseBytes: meta.responseBytes,
				DecodedResponseBytes: meta.decodedResponseBytes, ContentType: meta.contentType,
				ContentEncoding: meta.contentEncoding,
			}
		}
		kind := protocol.Classify(n, serverMessage)
		if protocol.AuthCode(rawCode, serverMessage) {
			kind = protocol.KindAuth
		}
		if convErr != nil {
			n = 0
		}
		return nil, &CodeError{
			Code: n, RawCode: rawCode, Name: serverName, Message: serverMessage, Kind: kind,
			HTTPStatus: status, Method: meta.method, Path: meta.path,
			ResponseBytes: meta.responseBytes, DecodedResponseBytes: meta.decodedResponseBytes,
			ContentType: meta.contentType, ContentEncoding: meta.contentEncoding,
		}
	}
	if baseStatus := protocol.BaseStatus(body); protocol.DeviceRejected(baseStatus) {
		return nil, &CodeError{
			Code: baseStatus, RawCode: strconv.Itoa(baseStatus), Name: "DEVICE_REJECTED",
			Kind: protocol.KindDeviceRejected, HTTPStatus: status, Method: meta.method,
			Path: meta.path, ResponseBytes: meta.responseBytes,
			DecodedResponseBytes: meta.decodedResponseBytes, ContentType: meta.contentType,
			ContentEncoding: meta.contentEncoding,
		}
	}
	return body, nil
}""",
)

replace_once(
    "bindings/internal/dispatch/dispatch.go",
    """	return map[string]any{
		"code":         code,
		"message":      err.Error(),
		"retryable":    sdk.Retryable(err),
		"retryAfterMs": sdk.RetryAfter(err, 0).Milliseconds(),
	}
}""",
    """	out := map[string]any{
		"code":         code,
		"message":      err.Error(),
		"retryable":    sdk.Retryable(err),
		"retryAfterMs": sdk.RetryAfter(err, 0).Milliseconds(),
	}
	var service *sdk.CodeError
	if errors.As(err, &service) {
		serverCode := service.RawCode
		if serverCode == "" && service.Code != 0 {
			serverCode = fmt.Sprint(service.Code)
		}
		out["serverCode"] = serverCode
		out["serverName"] = service.Name
		out["serverMessage"] = service.Message
		out["httpStatus"] = service.HTTPStatus
		out["requestMethod"] = service.Method
		out["requestPath"] = service.Path
		out["responseBytes"] = service.ResponseBytes
		out["decodedResponseBytes"] = service.DecodedResponseBytes
		out["responseContentType"] = service.ContentType
		out["responseContentEncoding"] = service.ContentEncoding
		return out
	}
	var api *sdk.APIError
	if errors.As(err, &api) {
		out["serverCode"] = api.Code
		out["serverName"] = api.Name
		out["serverMessage"] = api.Message
		out["httpStatus"] = api.HTTPStatus
		out["requestMethod"] = api.Method
		out["requestPath"] = api.Path
		out["responseBytes"] = api.ResponseBytes
		out["decodedResponseBytes"] = api.DecodedResponseBytes
		out["responseContentType"] = api.ContentType
		out["responseContentEncoding"] = api.ContentEncoding
		return out
	}
	var empty *sdk.AnonymousResponseError
	if errors.As(err, &empty) {
		out["httpStatus"] = empty.HTTPStatus
		out["requestMethod"] = empty.Method
		out["requestPath"] = empty.Path
		out["responseBytes"] = empty.ResponseBytes
		out["decodedResponseBytes"] = empty.DecodedResponseBytes
		out["responseContentType"] = empty.ContentType
		out["responseContentEncoding"] = empty.ContentEncoding
	}
	return out
}""",
)

replace_once(
    "bindings/mobile/android/src/main/kotlin/dev/openhongguo/Errors.kt",
    """    /** 服务端建议的等待时间，单位毫秒；0 表示没有建议。 */
    val retryAfterMs: Long = 0,
) : Exception(message) {""",
    """    /** 服务端建议的等待时间，单位毫秒；0 表示没有建议。 */
    val retryAfterMs: Long = 0,
    /** 服务端原始业务码，字符串形式保留前导零。 */
    val serverCode: String? = null,
    /** 服务端业务码名称（SDK 能识别时提供）。 */
    val serverName: String? = null,
    /** 服务端原始 message 字段。 */
    val serverMessage: String? = null,
    /** HTTP 状态码，与服务端业务码分开。 */
    val httpStatus: Int? = null,
    /** 请求方法和去掉 query 的 host/path。 */
    val requestMethod: String? = null,
    val requestPath: String? = null,
    /** 实际收到的响应字节数，以及解压后的应用层字节数。 */
    val responseBytes: Int? = null,
    val decodedResponseBytes: Int? = null,
    val responseContentType: String? = null,
    val responseContentEncoding: String? = null,
) : Exception(message) {""",
)

replace_once(
    "bindings/mobile/android/src/main/kotlin/dev/openhongguo/Errors.kt",
    """            retryable = o.optBoolean("retryable"),
            retryAfterMs = o.optLong("retryAfterMs"),
        )""",
    """            retryable = o.optBoolean("retryable"),
            retryAfterMs = o.optLong("retryAfterMs"),
            serverCode = o.nullableString("serverCode"),
            serverName = o.nullableString("serverName"),
            serverMessage = o.nullableString("serverMessage"),
            httpStatus = o.nullableInt("httpStatus"),
            requestMethod = o.nullableString("requestMethod"),
            requestPath = o.nullableString("requestPath"),
            responseBytes = o.nullableInt("responseBytes"),
            decodedResponseBytes = o.nullableInt("decodedResponseBytes"),
            responseContentType = o.nullableString("responseContentType"),
            responseContentEncoding = o.nullableString("responseContentEncoding"),
        )""",
)

with (ROOT / "bindings/mobile/android/src/main/kotlin/dev/openhongguo/Errors.kt").open("a", encoding="utf-8") as f:
    f.write("""

private fun JSONObject.nullableString(name: String): String? =
    if (!has(name) || isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }

private fun JSONObject.nullableInt(name: String): Int? =
    if (!has(name) || isNull(name)) null else optInt(name)
""")

replace_once(
    "sdk/errors_test.go",
    "func TestCodeErrorMapsToOneSentinel(t *testing.T) {",
    """func TestAnonymousResponseErrorKeepsLegacySentinel(t *testing.T) {
	err := &AnonymousResponseError{HTTPStatus: 200, ResponseBytes: 0, DecodedResponseBytes: 0}
	if !errors.Is(err, ErrAnonymousLimited) {
		t.Fatalf("empty response no longer matches ErrAnonymousLimited: %v", err)
	}
}

func TestCodeErrorPreservesLiteralServerCode(t *testing.T) {
	err := &CodeError{Code: 100103, RawCode: "00100103", Name: "PARAM_INVALID", Message: "invalid"}
	if got := err.Error(); !stringsContains(got, "code 00100103") {
		t.Fatalf("error lost the server's literal code: %s", got)
	}
}

func TestCodeErrorMapsToOneSentinel(t *testing.T) {""",
)

replace_once(
    "sdk/catalog_test.go",
    "func TestAnonymousReadsExposeIDsAndTitles(t *testing.T) {",
    """func TestSearchErrorPreservesServerBusinessDetails(t *testing.T) {
	body := []byte(`{"code":"00100103","message":"server rejected this request"}`)
	client, _ := testClient(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		switch r.URL.Path {
		case protocol.PathRegister:
			_, _ = w.Write(fixture(t, "register-response.json"))
		case protocol.PathSearch:
			_, _ = w.Write(body)
		default:
			http.NotFound(w, r)
		}
	}))
	_, err := client.Search(context.Background(), "fixture", sdk.SearchOptions{})
	var service *sdk.CodeError
	if !errors.As(err, &service) {
		t.Fatalf("expected CodeError, got %T: %v", err, err)
	}
	if service.RawCode != "00100103" || service.Name != "PARAM_INVALID" {
		t.Fatalf("server business code was normalized or lost: %+v", service)
	}
	if service.Message != "server rejected this request" || service.HTTPStatus != http.StatusOK {
		t.Fatalf("server message/status lost: %+v", service)
	}
	if service.ResponseBytes != len(body) || service.DecodedResponseBytes != len(body) {
		t.Fatalf("response sizes = %d/%d, want %d", service.ResponseBytes, service.DecodedResponseBytes, len(body))
	}
	if !strings.HasSuffix(service.Path, protocol.PathSearch) || service.Method == "" || service.ContentType == "" {
		t.Fatalf("request metadata incomplete: %+v", service)
	}
}

func TestSearchEmptyResponseRetainsHTTPMetadata(t *testing.T) {
	client, _ := testClient(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case protocol.PathRegister:
			_, _ = w.Write(fixture(t, "register-response.json"))
		case protocol.PathSearch:
			w.WriteHeader(http.StatusOK)
		default:
			http.NotFound(w, r)
		}
	}))
	_, err := client.Search(context.Background(), "fixture", sdk.SearchOptions{})
	if !errors.Is(err, sdk.ErrAnonymousLimited) {
		t.Fatalf("empty response error = %v", err)
	}
	var empty *sdk.AnonymousResponseError
	if !errors.As(err, &empty) {
		t.Fatalf("expected AnonymousResponseError, got %T", err)
	}
	if empty.HTTPStatus != http.StatusOK || empty.ResponseBytes != 0 || empty.DecodedResponseBytes != 0 {
		t.Fatalf("empty response metadata = %+v", empty)
	}
	if !strings.HasSuffix(empty.Path, protocol.PathSearch) || empty.Method == "" {
		t.Fatalf("empty response request metadata incomplete: %+v", empty)
	}
}

func TestAnonymousReadsExposeIDsAndTitles(t *testing.T) {""",
)

replace_once(
    "bindings/internal/dispatch/dispatch_test.go",
    "internal/protocol/parse.go",
    "internal/protocol/hot_search_flexible_test.go",
    """	"github.com/beilunyang/openhongguo/bindings/internal/fixtures"
	"github.com/beilunyang/openhongguo/sdk""",
    """	"github.com/beilunyang/openhongguo/bindings/internal/fixtures"
	"github.com/beilunyang/openhongguo/internal/protocol"
	"github.com/beilunyang/openhongguo/sdk""",
)

replace_once(
    "bindings/internal/dispatch/dispatch_test.go",
    "func TestCallCancelled(t *testing.T) {",
    """func TestErrorCarriesStructuredServerDetails(t *testing.T) {
	service := &sdk.CodeError{
		Code: 100103, RawCode: "00100103", Name: "PARAM_INVALID",
		Message: "original server message", Kind: protocol.KindParam,
		HTTPStatus: 200, Method: "POST", Path: "api.example/novel/player/video_model/v1/",
		ResponseBytes: 87, DecodedResponseBytes: 87,
		ContentType: "application/json", ContentEncoding: "gzip",
	}
	got := dispatch.Error(service)
	for key, want := range map[string]any{
		"serverCode": "00100103",
		"serverName": "PARAM_INVALID",
		"serverMessage": "original server message",
		"httpStatus": 200,
		"requestMethod": "POST",
		"requestPath": "api.example/novel/player/video_model/v1/",
		"responseBytes": 87,
		"decodedResponseBytes": 87,
		"responseContentType": "application/json",
		"responseContentEncoding": "gzip",
	} {
		if got[key] != want {
			t.Errorf("%s = %#v, want %#v", key, got[key], want)
		}
	}

	empty := &sdk.AnonymousResponseError{
		HTTPStatus: 200, Method: "POST", Path: "api.example/novel/player/video_model/v1/",
		ResponseBytes: 0, DecodedResponseBytes: 0,
	}
	got = dispatch.Error(empty)
	if got["code"] != "ANONYMOUS_LIMITED" || got["httpStatus"] != 200 || got["responseBytes"] != 0 {
		t.Fatalf("empty response details = %#v", got)
	}
}

func TestCallCancelled(t *testing.T) {""",
)

replace_once(
    "bindings/mobile/android/src/test/kotlin/dev/openhongguo/ClientTest.kt",
    """    @Test
    fun unknownErrorCodeMapsToUnknown() {""",
    '''    @Test
    fun serverResponseDetailsSurviveTheGoBridge() = runBlocking {
        val engine = FakeEngine { _, _ ->
            """{"error":{"code":"PARAM_INVALID","message":"openhongguo: original server message (code 00100103, PARAM_INVALID)","retryable":false,"retryAfterMs":0,"serverCode":"00100103","serverName":"PARAM_INVALID","serverMessage":"original server message","httpStatus":200,"requestMethod":"POST","requestPath":"api.example/novel/player/video_model/v1/","responseBytes":87,"decodedResponseBytes":87,"responseContentType":"application/json","responseContentEncoding":"gzip"}}"""
        }
        try {
            OpenhongguoClient(engine).hotSearch()
            fail("no exception")
        } catch (e: OpenhongguoException) {
            assertEquals(ErrorCode.PARAM_INVALID, e.code)
            assertEquals("00100103", e.serverCode)
            assertEquals("PARAM_INVALID", e.serverName)
            assertEquals("original server message", e.serverMessage)
            assertEquals(200, e.httpStatus)
            assertEquals("POST", e.requestMethod)
            assertEquals("api.example/novel/player/video_model/v1/", e.requestPath)
            assertEquals(87, e.responseBytes)
            assertEquals(87, e.decodedResponseBytes)
            assertEquals("application/json", e.responseContentType)
            assertEquals("gzip", e.responseContentEncoding)
        }
    }

    @Test
    fun unknownErrorCodeMapsToUnknown() {''',
)


replace_once(
    "sdk/device.go",
    '''"crypto/rand"
	"encoding/hex"
	"io"
	"time"''',
    '''"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"time"''',
)

replace_once(
    "sdk/device.go",
    "func uuid(b []byte) string {",
    """// profileDiagnostic returns comparable, non-secret fingerprints and the
// configured device descriptor. It never emits raw IDs, cookies or tokens.
func profileDiagnostic(p *DeviceProfile) string {
	if p == nil {
		return "profile=missing"
	}
	local := sha256.Sum256([]byte(fmt.Sprintf("%s\\x00%s\\x00%s\\x00%s\\x00%s",
		p.CDID, p.OpenUDID, p.ClientUDID, p.OAID, p.ReqID)))
	serverFP := "missing"
	if p.DeviceID != "" || p.InstallID != "" {
		server := sha256.Sum256([]byte(p.DeviceID + "\\x00" + p.InstallID))
		serverFP = hex.EncodeToString(server[:6])
	}
	device := "unknown"
	if p.Device != nil {
		d := p.Device
		device = fmt.Sprintf("%s/%s os=%s api=%d build=%s resolution=%s dpi=%d channel=%s",
			d.Brand, d.Model, d.OSVersion, d.OSAPI, d.Build, d.Resolution, d.DPI, d.Channel)
	}
	return fmt.Sprintf(
		"local_fp=%s server_fp=%s created_at=%s device={%s} device_id_present=%t install_id_present=%t guest_ticket_present=%t store_region_present=%t",
		hex.EncodeToString(local[:6]), serverFP, p.CreatedAt.UTC().Format(time.RFC3339Nano),
		device, p.DeviceID != "" && p.DeviceID != "0", p.InstallID != "" && p.InstallID != "0",
		p.TTReq != "", p.StoreRegion != "",
	)
}

func uuid(b []byte) string {""",
)

replace_once(
    "sdk/client.go",
    """	if err := c.profileStore.Save(ctx, p); err != nil {
		return nil, err
	}
	return p, nil
}

func guestReady""",
    """	if err := c.profileStore.Save(ctx, p); err != nil {
		return nil, err
	}
	if c.logger != nil {
		c.logger.Printf("anonymous registration succeeded: %s", profileDiagnostic(p))
	}
	return p, nil
}

func guestReady""",
)

replace_once(
    "sdk/media.go",
    """		c.ensurePlaybackDeviceActivated(ctx, p)
		if err := ctx.Err(); err != nil {""",
    """		c.ensurePlaybackDeviceActivated(ctx, p)
		if c.logger != nil {
			c.logger.Printf("catalog profile: %s", profileDiagnostic(p))
		}
		if err := ctx.Err(); err != nil {""",
)


replace_once(
    "sdk/media.go",
    """			p = refreshed
			miniGeneration = generation""",
    """			p = refreshed
			if c.logger != nil {
				c.logger.Printf("active playback profile refreshed: %s", profileDiagnostic(p))
			}
			miniGeneration = generation""",
)

replace_once(
    "sdk/media.go",
    """		p = playbackProfile
		refreshMiniReelRoute := func(route string, call func() (*model.Playback, error)) (*model.Playback, error) {""",
    """		p = playbackProfile
		if c.logger != nil {
			c.logger.Printf("active playback profile: %s", profileDiagnostic(p))
		}
		refreshMiniReelRoute := func(route string, call func() (*model.Playback, error)) (*model.Playback, error) {""",
)
replace_if_present_once(
    "sdk/media.go",
    """	for attempt := 0; attempt < 2; attempt++ {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		ticket := c.clock().UnixMilli()
		query, headers, err := c.playbackSigner.Sign(""",
    """	for attempt := 0; attempt < 2; attempt++ {
		if c.logger != nil {
			c.logger.Printf("playback V5 attempt path=%s attempt=%d/2", path, attempt+1)
		}
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		ticket := c.clock().UnixMilli()
		query, headers, err := c.playbackSigner.Sign(""",
)

replace_if_present_once(
    "sdk/media.go",
    """	for attempt := 0; attempt < 2; attempt++ {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		query, headers, err := c.playbackSigner.Sign(""",
    """	for attempt := 0; attempt < 2; attempt++ {
		if c.logger != nil {
			c.logger.Printf("playback V5 attempt path=%s attempt=%d/2", path, attempt+1)
		}
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		query, headers, err := c.playbackSigner.Sign(""",
)

replace_once(
    "sdk/media.go",
    """		raw, _, err := c.doRaw(ctx, "POST", c.apiOrigin+path+"?"+query, headers, body)
		if ctxErr := ctx.Err(); ctxErr != nil {""",
    """		raw, _, err := c.doRaw(ctx, "POST", c.apiOrigin+path+"?"+query, headers, body)
		if err != nil && c.logger != nil {
			c.logger.Printf("playback V5 attempt path=%s attempt=%d/2 failed: %v", path, attempt+1, err)
		}
		if ctxErr := ctx.Err(); ctxErr != nil {""",
)



replace_once(
    "sdk/media.go",
    """							query, headers := sign.SignPlaybackPOST(protocol.PathPlayback, protocol.DeviceQueryPairs(c.identity(p)), ticket, p.DeviceID, protocol.VersionName, legacyBody, nil)
							raw, _, legacyErr := c.doRaw(ctx, "POST", c.apiOrigin+protocol.PathPlayback+"?"+query, anonymousHeaders(c, p, ticket, headers), legacyBody)
							if ctxErr := ctx.Err(); ctxErr != nil {""",
    """							query, headers := sign.SignPlaybackPOST(protocol.PathPlayback, protocol.DeviceQueryPairs(c.identity(p)), ticket, p.DeviceID, protocol.VersionName, legacyBody, nil)
							if c.logger != nil {
								c.logger.Printf("playback legacy fallback attempt")
							}
							raw, _, legacyErr := c.doRaw(ctx, "POST", c.apiOrigin+protocol.PathPlayback+"?"+query, anonymousHeaders(c, p, ticket, headers), legacyBody)
							if legacyErr != nil && c.logger != nil {
								c.logger.Printf("playback legacy fallback failed: %v", legacyErr)
							}
							if ctxErr := ctx.Err(); ctxErr != nil {""",
)

replace_once(
    "sdk/reset.go",
    """func (c *Client) resetDevice(ctx context.Context) error {
	if c.profileStore == nil {
		return ErrInvalidOptions
	}

	// Serialize the entire replacement with ordinary guest loads so no request
	// can observe a half-cleared profile or race the new registration.
	c.guestMu.Lock()
	defer c.guestMu.Unlock()

	previous, err := c.profileStore.Load(ctx)
	if err != nil && !errors.Is(err, ErrProfileNotFound) {
		return err
	}
	previous = cloneDeviceProfile(previous)

	if err := c.profileStore.Reset(ctx); err != nil {
		return err
	}
	if _, err := c.loadOrRegisterLocked(ctx, false); err != nil {
		// Registration or persistence failed. Restore the last known usable
		// identity rather than leaving the app with an empty/broken profile.
		if previous != nil {
			if restoreErr := c.profileStore.Save(ctx, previous); restoreErr != nil {
				return errors.Join(err, fmt.Errorf("restore previous anonymous profile: %w", restoreErr))
			}
		}
		return err
	}
	// The independent playback identity may have been rejected too; do not reuse it after rotating the catalog profile.
	c.invalidateMiniReelIdentity()
	return nil
}""",
    """func (c *Client) resetDevice(ctx context.Context) error {
	if c.profileStore == nil {
		return ErrInvalidOptions
	}

	// Serialize manual profile replacement with ordinary guest loads.
	c.guestMu.Lock()
	defer c.guestMu.Unlock()

	previous, err := c.profileStore.Load(ctx)
	if err != nil && !errors.Is(err, ErrProfileNotFound) {
		return err
	}
	previous = cloneDeviceProfile(previous)
	if before := profileDiagnostic(previous); c.logger != nil && before != "" {
		c.logger.Printf("anonymous profile before reset: %s", before)
	}
	if err := c.profileStore.Reset(ctx); err != nil {
		if c.logger != nil {
			c.logger.Printf("anonymous profile reset failed: %v", err)
		}
		return err
	}
	if _, err := c.loadOrRegisterLocked(ctx, false); err != nil {
		if c.logger != nil {
			c.logger.Printf("anonymous profile after reset: registration failed: %v", err)
		}
		if previous != nil {
			if restoreErr := c.profileStore.Save(ctx, previous); restoreErr != nil {
				return errors.Join(err, fmt.Errorf("restore previous anonymous profile: %w", restoreErr))
			}
			if c.logger != nil {
				c.logger.Printf("anonymous profile restore succeeded: %s", profileDiagnostic(previous))
			}
		}
		return err
	}
	c.invalidateMiniReelIdentity()
	after, loadErr := c.profileStore.Load(ctx)
	if loadErr == nil && c.logger != nil {
		c.logger.Printf("anonymous profile after reset: %s", profileDiagnostic(after))
	}
	return nil
}""",
)




with (ROOT / "sdk/profile_diagnostic_test.go").open("w", encoding="utf-8") as f:
    f.write("""package sdk

import (
	"strings"
	"testing"
	"time"

	"github.com/beilunyang/openhongguo/sdk/model"
)

func TestProfileDiagnosticIsComparableWithoutExposingIdentifiers(t *testing.T) {
	device := model.DefaultDevice
	if device.Brand != "Xiaomi" || device.Model != "24129PN74C" || device.OSVersion != "15" || device.OSAPI != 35 {
		t.Fatalf("SDK default device is not Xiaomi 15: %+v", device)
	}
	p := &DeviceProfile{
		CDID: "secret-cdid-value", OpenUDID: "secret-openudid",
		ClientUDID: "secret-clientudid", OAID: "secret-oaid",
		ReqID: "secret-reqid", DeviceID: "server-device-secret",
		InstallID: "server-install-secret", DeviceToken: "never-log-this",
		CreatedAt: time.Unix(10, 0).UTC(),
		Device: &device,
	}
	got := profileDiagnostic(p)
	for _, secret := range []string{
		p.CDID, p.OpenUDID, p.ClientUDID, p.OAID, p.ReqID,
		p.DeviceID, p.InstallID, p.DeviceToken,
	} {
		if strings.Contains(got, secret) {
			t.Fatalf("diagnostic leaked raw identity %q: %s", secret, got)
		}
	}
	if !strings.Contains(got, "local_fp=") || !strings.Contains(got, "server_fp=") {
		t.Fatalf("diagnostic missed identity fingerprints: %s", got)
	}
	for _, want := range []string{
		device.Brand + "/" + device.Model,
		"os=" + device.OSVersion,
		"api=35",
		"build=" + device.Build,
		"resolution=" + device.Resolution,
		"dpi=460",
		"channel=" + device.Channel,
	} {
		if !strings.Contains(got, want) {
			t.Errorf("diagnostic does not contain SDK device field %q: %s", want, got)
		}
	}
	q := *p
	q.CDID = "a-different-local-id"
	if profileDiagnostic(&q) == got {
		t.Fatal("different local identity produced the same diagnostic fingerprint")
	}
}
""")



# Empty HTTP 2xx playback bodies remain ambiguous on TV and must not rotate
# the profile. Keep explicit DEVICE_REJECTED handling and allow only the
# observed playback business code 110001 to rotate a profile.
replace_once(
    "sdk/reset.go",
    """func needsFreshDevice(err error, playback bool) bool {
	if errors.Is(err, ErrDeviceRejected) {
		return true
	}
	if !playback {
		return false
	}
	if errors.Is(err, ErrAnonymousLimited) {
		return true
	}
	// Observed playback APIs can refuse an otherwise valid anonymous profile
	// with HTTP 200 and business code 110001 ("未知异常"/"unknown error").
	// Replaying the same request with the same iid/device_id does not clear it;
	// a newly registered profile does. Keep this interpretation playback-only.
	var code *CodeError
	return errors.As(err, &code) && code.Code == 110001
}""",
    """func needsFreshDevice(err error, playback bool) bool {
	if errors.Is(err, ErrDeviceRejected) {
		return true
	}
	if !playback {
		return false
	}
	// TV intentionally does not rotate on empty HTTP 2xx bodies; only the
	// explicit playback business code 110001 triggers this recovery.
	var code *CodeError
	return errors.As(err, &code) && code.Code == 110001
}""",
)

# Replace whole test functions by name so the patch stays robust to formatting.
def replace_function(path: str, old_name: str, new_source: str) -> None:
    file = ROOT / path
    source = file.read_text(encoding="utf-8")
    marker = f"func {old_name}("
    start = source.find(marker)
    if start < 0:
        raise SystemExit(f"{path}: function {old_name} not found")
    end = source.find("\nfunc ", start + len(marker))
    if end < 0:
        end = len(source)
    file.write_text(source[:start] + new_source.rstrip() + source[end:], encoding="utf-8")

replace_function(
    "sdk/reset_test.go",
    "TestEmptyPlaybackMovesToFreshDevice",
    """func TestEmptyPlaybackDoesNotRotateDevice(t *testing.T) {
	s := &devicePerRequest{emptyFor: 1}
	client, logs := resetClient(t, s.handler(t), nil)
	_, err := client.ResolvePlayback(context.Background(), "7100000000000201", sdk.PlaybackOptions{})
	if !errors.Is(err, sdk.ErrAnonymousLimited) {
		t.Fatalf("err = %v", err)
	}
	if s.registers != 1 || s.playbacks != 3 {
		t.Fatalf("empty response rotated identity: registers = %d playbacks = %d", s.registers, s.playbacks)
	}
	if strings.Contains(strings.Join(logs.lines, "\\n"), "registering a new one") {
		t.Fatalf("empty response triggered a device reset: %q", logs.lines)
	}
}""",
)

replace_function(
    "sdk/reset_test.go",
    "TestEmptyPlaybackGivesUpAfterDefaultResets",
    """func TestPersistentEmptyPlaybackDoesNotConsumeResetBudget(t *testing.T) {
	s := &devicePerRequest{emptyFor: 99}
	client, _ := resetClient(t, s.handler(t), nil)
	_, err := client.ResolvePlayback(context.Background(), "7100000000000201", sdk.PlaybackOptions{})
	if !errors.Is(err, sdk.ErrAnonymousLimited) {
		t.Fatalf("err = %v", err)
	}
	if s.registers != 1 || s.playbacks != 3 {
		t.Fatalf("empty response consumed reset budget: registers = %d playbacks = %d", s.registers, s.playbacks)
	}
}""",
)

replace_function(
    "sdk/reset_test.go",
    "TestConcurrentFailuresRegisterOneDevice",
    """func TestConcurrentEmptyResponsesKeepOneDevice(t *testing.T) {
	s := &devicePerRequest{emptyFor: 1}
	client, _ := resetClient(t, s.handler(t), nil)
	if _, err := client.Search(context.Background(), "短剧", sdk.SearchOptions{}); err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	errs := make(chan error, 8)
	for range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, err := client.ResolvePlayback(context.Background(), "7100000000000201", sdk.PlaybackOptions{})
			errs <- err
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		if !errors.Is(err, sdk.ErrAnonymousLimited) {
			t.Fatalf("expected empty-response error, got %v", err)
		}
	}
	if s.registers != 1 {
		t.Fatalf("empty responses caused concurrent identity churn: registers = %d, want 1", s.registers)
	}
}""",
)

replace_if_present_once(
    "internal/protocol/parse_test.go",
    """"series_title":"Fixture Lantern Court"}""",
    """"series_title":"Fixture Lantern Court","series_cover":"https://media.invalid/search-cover.jpg"}""",
)

write_once("sdk/anonymous_decode_test.go", r'''package sdk

import (
	"errors"
	"testing"
)

func TestMalformedCompressedErrorBodyPreservesHTTPStatus(t *testing.T) {
	response := &Response{
		StatusCode: 429,
		Headers: map[string]string{
			"Content-Type": "application/json",
			"Content-Encoding": "gzip",
		},
		Body: []byte("not-a-valid-gzip-stream"),
	}
	_, err := readAnonymous(response, "GET", "https://api.example.test/v1/play?token=private")
	if err == nil {
		t.Fatal("expected malformed error body to return an HTTP error")
	}
	var apiErr *APIError
	if !errors.As(err, &apiErr) {
		t.Fatalf("error type = %T, want *APIError: %v", err, err)
	}
	if apiErr.HTTPStatus != 429 {
		t.Fatalf("HTTP status = %d, want 429", apiErr.HTTPStatus)
	}
	if !errors.Is(err, ErrRateLimited) {
		t.Fatalf("error = %v, want ErrRateLimited classification", err)
	}
	if apiErr.Method != "GET" || apiErr.Path != "api.example.test/v1/play" {
		t.Fatalf("request metadata leaked or changed: method=%q path=%q", apiErr.Method, apiErr.Path)
	}
	if apiErr.ResponseBytes != len(response.Body) {
		t.Fatalf("response bytes = %d, want %d", apiErr.ResponseBytes, len(response.Body))
	}
}
''')

replace_function(
    "internal/protocol/parse.go",
    "ParseHotSearch",
    r'''func ParseHotSearch(raw []byte) (*model.HotSearch, error) {
	var env struct {
		Code  flexString `json:"code"`
		Cells []struct {
			LynxData json.RawMessage `json:"lynx_data"`
		} `json:"data"`
	}
	if err := json.Unmarshal(raw, &env); err != nil {
		return nil, err
	}
	if env.Code.String() != "" && env.Code.String() != "0" {
		return nil, fmt.Errorf("plan code %s", env.Code.String())
	}

	type hotRow struct {
		ID      flexString `json:"series_id"`
		IDString flexString `json:"series_id_str"`
		Title   string     `json:"title"`
		Cover   string     `json:"cover"`
		Count   flexInt    `json:"episode_cnt"`
		Type    flexInt    `json:"content_type"`
		Tips    string     `json:"card_tips"`
		RecText string     `json:"rec_text"`
		Tag     struct {
			Text string `json:"text"`
		} `json:"tag_info"`
	}
	type hotTopicInfo struct {
		Content string `json:"content"`
	}
	type hotTopicWire struct {
		ID    flexString      `json:"topic_id"`
		Title string          `json:"title"`
		URL   string          `json:"url"`
		Info  json.RawMessage `json:"secondary_info_list"`
	}
	type hotTopic struct {
		ID    flexString
		Title string
		URL   string
		Info  []hotTopicInfo
	}
	type hotCellWire struct {
		Name   string          `json:"cell_name"`
		Rows   json.RawMessage `json:"video_data"`
		Topics json.RawMessage `json:"video_topic"`
		Boards json.RawMessage `json:"cell_data"`
	}
	type hotCell struct {
		Name   string
		Rows   []hotRow
		Topics []hotTopic
		Boards []hotCell
	}

	// Some devices/experiments return single objects where the normal response
	// uses arrays. Accept both forms plus common list wrappers.
	decodeEntries := func(raw json.RawMessage) ([]json.RawMessage, error) {
		data := bytes.TrimSpace(raw)
		if len(data) == 0 || string(data) == "null" {
			return nil, nil
		}
		if data[0] == '"' {
			var text string
			if err := json.Unmarshal(data, &text); err != nil {
				return nil, err
			}
			data = bytes.TrimSpace([]byte(text))
			if len(data) == 0 || string(data) == "null" {
				return nil, nil
			}
		}
		switch data[0] {
		case '[':
			var entries []json.RawMessage
			if err := json.Unmarshal(data, &entries); err != nil {
				return nil, err
			}
			return entries, nil
		case '{':
			var wrapper map[string]json.RawMessage
			if err := json.Unmarshal(data, &wrapper); err == nil {
				for _, key := range []string{"items", "list", "rows", "data", "results"} {
					nested := bytes.TrimSpace(wrapper[key])
					if len(nested) > 0 && nested[0] == '[' {
						var entries []json.RawMessage
						if err := json.Unmarshal(nested, &entries); err == nil {
							return entries, nil
						}
					}
				}
			}
			return []json.RawMessage{append(json.RawMessage(nil), data...)}, nil
		default:
			return nil, fmt.Errorf("expected JSON array or object")
		}
	}

	var decodeCell func(json.RawMessage) (hotCell, error)
	var decodeCells func(json.RawMessage) ([]hotCell, error)
	decodeCell = func(raw json.RawMessage) (hotCell, error) {
		var wire hotCellWire
		if err := json.Unmarshal(raw, &wire); err != nil {
			return hotCell{}, err
		}
		cell := hotCell{Name: strings.TrimSpace(wire.Name)}
		rows, err := decodeEntries(wire.Rows)
		if err != nil {
			return hotCell{}, fmt.Errorf("video_data: %w", err)
		}
		for _, entry := range rows {
			var row hotRow
			if err := json.Unmarshal(entry, &row); err != nil {
				return hotCell{}, fmt.Errorf("video_data item: %w", err)
			}
			cell.Rows = append(cell.Rows, row)
		}

		topics, err := decodeEntries(wire.Topics)
		if err != nil {
			return hotCell{}, fmt.Errorf("video_topic: %w", err)
		}
		for _, entry := range topics {
			var topicWire hotTopicWire
			if err := json.Unmarshal(entry, &topicWire); err != nil {
				return hotCell{}, fmt.Errorf("video_topic item: %w", err)
			}
			topic := hotTopic{ID: topicWire.ID, Title: topicWire.Title, URL: topicWire.URL}
			info, err := decodeEntries(topicWire.Info)
			if err != nil {
				return hotCell{}, fmt.Errorf("secondary_info_list: %w", err)
			}
			for _, infoEntry := range info {
				var row hotTopicInfo
				if err := json.Unmarshal(infoEntry, &row); err != nil {
					return hotCell{}, fmt.Errorf("secondary_info_list item: %w", err)
				}
				topic.Info = append(topic.Info, row)
			}
			cell.Topics = append(cell.Topics, topic)
		}
		cell.Boards, err = decodeCells(wire.Boards)
		if err != nil {
			return hotCell{}, fmt.Errorf("cell_data: %w", err)
		}
		return cell, nil
	}
	decodeCells = func(raw json.RawMessage) ([]hotCell, error) {
		data := bytes.TrimSpace(raw)
		if len(data) == 0 || string(data) == "null" {
			return nil, nil
		}
		if data[0] == '"' {
			var text string
			if err := json.Unmarshal(data, &text); err != nil {
				return nil, err
			}
			data = bytes.TrimSpace([]byte(text))
			if len(data) == 0 || string(data) == "null" {
				return nil, nil
			}
		}
		if data[0] == '{' {
			var fields map[string]json.RawMessage
			if err := json.Unmarshal(data, &fields); err != nil {
				return nil, err
			}
			_, hasName := fields["cell_name"]
			_, hasRows := fields["video_data"]
			_, hasTopics := fields["video_topic"]
			_, hasBoards := fields["cell_data"]
			if !hasName && !hasRows && !hasTopics && !hasBoards {
				for _, key := range []string{"cells", "cell_list", "data", "items", "list", "results"} {
					nested, ok := fields[key]
					if !ok {
						continue
					}
					cells, err := decodeCells(nested)
					if err == nil && len(cells) > 0 {
						return cells, nil
					}
				}
				return nil, fmt.Errorf("object has no recognized hot-search cell or wrapper")
			}
		}
		entries, err := decodeEntries(json.RawMessage(data))
		if err != nil {
			return nil, err
		}
		cells := make([]hotCell, 0, len(entries))
		for _, entry := range entries {
			cell, err := decodeCell(entry)
			if err != nil {
				return nil, err
			}
			cells = append(cells, cell)
		}
		return cells, nil
	}

	items := func(rows []hotRow) []model.HotItem {
		var out []model.HotItem
		for _, row := range rows {
			// Match Core V2: prefer the lossless string ID, then fall back to
			// the legacy series_id field used by older response variants.
			seriesID := row.IDString.String()
			if seriesID == "" {
				seriesID = row.ID.String()
			}
			if seriesID == "" {
				continue
			}
			out = append(out, model.HotItem{
				Position: len(out) + 1, SeriesID: seriesID, Title: row.Title,
				CoverURL: row.Cover, CoverExpiresAt: URLLifetime(row.Cover),
				EpisodeCount: int(row.Count), ContentType: model.ContentType(row.Type),
				SearchScore: row.Tips, Heat: row.RecText, Tag: row.Tag.Text,
			})
		}
		return out
	}
	out := &model.HotSearch{}
	appendBoard := func(cell hotCell) {
		board := model.HotBoard{Name: cell.Name, Items: items(cell.Rows)}
		for _, topic := range cell.Topics {
			parsed := model.HotTopic{ID: topic.ID.String(), Title: topic.Title, Query: topicQuery(topic.URL)}
			if len(topic.Info) > 0 {
				parsed.Heat = topic.Info[0].Content
			}
			board.Topics = append(board.Topics, parsed)
		}
		if len(board.Items) > 0 || len(board.Topics) > 0 {
			out.Boards = append(out.Boards, board)
		}
	}

	var firstErr error
	for _, outer := range env.Cells {
		cells, err := decodeCells(outer.LynxData)
		if err != nil {
			if firstErr == nil {
				firstErr = fmt.Errorf("lynx_data: %w", err)
			}
			continue
		}
		for _, cell := range cells {
			isBoard := strings.Contains(cell.Name, "榜") || len(cell.Topics) > 0
			if len(cell.Rows) > 0 {
				if isBoard {
					appendBoard(cell)
				} else {
					out.Guesses = append(out.Guesses, items(cell.Rows)...)
				}
			} else if isBoard {
				appendBoard(cell)
			}
			for _, nested := range cell.Boards {
				appendBoard(nested)
			}
		}
	}
	if len(out.Boards) == 0 && len(out.Guesses) == 0 && firstErr != nil {
		return nil, firstErr
	}
	return out, nil
}''',
)

write_once("internal/protocol/hot_search_flexible_test.go", r'''package protocol

import "testing"

func TestParseHotSearchAcceptsNestedObjectCollectionFields(t *testing.T) {
	tests := []struct {
		name      string
		raw       string
		wantBoard    string
		wantSeriesID string
		wantGuess    bool
		wantTopic    bool
	}{
		{
			name: "mixed lynx components preserve lossless series ID",
			raw: "{\"code\":\"0\",\"data\":[{\"lynx_data\":\"{\\\"card_type\\\":\\\"search_banner\\\",\\\"enable\\\":true}\"},{\"lynx_data\":\"[{\\\"cell_name\\\":\\\"boards\\\",\\\"cell_data\\\":[{\\\"cell_name\\\":\\\"短剧热搜榜\\\",\\\"video_data\\\":[{\\\"series_id\\\":123,\\\"series_id_str\\\":\\\"7654321098765432109\\\",\\\"title\\\":\\\"字符串 ID 热搜\\\"}]}]}]\"}]}",
			wantBoard:    "短剧热搜榜",
			wantSeriesID: "7654321098765432109",
		},
		{
			name: "cell_data and video_data are objects",
			raw: "{\"code\":0,\"data\":[{\"lynx_data\":{\"cell_name\":\"\",\"cell_data\":{\"cell_name\":\"短剧热搜榜\",\"video_data\":{\"series_id\":\"7100000000000811\",\"title\":\"对象字段热搜\",\"content_type\":1,\"episode_cnt\":12}}}}]}",
			wantBoard: "短剧热搜榜",
		},
		{
			name: "single guess row is an object",
			raw: "{\"code\":0,\"data\":[{\"lynx_data\":{\"cell_name\":\"猜你想搜\",\"video_data\":{\"series_id\":\"7100000000000801\",\"title\":\"对象格式推荐\"}}}]}",
			wantGuess: true,
		},
		{
			name: "video_topic and secondary_info_list are objects",
			raw: "{\"code\":0,\"data\":[{\"lynx_data\":{\"cell_name\":\"热点话题榜\",\"video_topic\":{\"topic_id\":\"7100000000001015\",\"title\":\"对象话题\",\"url\":\"dragon8662://search?directQueryWord=测试\",\"secondary_info_list\":{\"content\":\"123万热度\"}}}}]}",
			wantBoard: "热点话题榜",
			wantTopic: true,
		},
		{
			name: "cell_data wrapper object contains board list",
			raw: "{\"code\":0,\"data\":[{\"lynx_data\":{\"cell_name\":\"\",\"cell_data\":{\"items\":[{\"cell_name\":\"短剧热搜榜\",\"video_data\":[{\"series_id\":\"7100000000000812\",\"title\":\"包装字段热搜\",\"episode_cnt\":18}]}]}}}]}",
			wantBoard: "短剧热搜榜",
		},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			hot, err := ParseHotSearch([]byte(tt.raw))
			if err != nil {
				t.Fatal(err)
			}
			if tt.wantSeriesID != "" {
				if len(hot.Boards) != 1 || len(hot.Boards[0].Items) != 1 ||
					hot.Boards[0].Items[0].SeriesID != tt.wantSeriesID {
					t.Fatalf("lossless series ID = %+v, want %q", hot.Boards, tt.wantSeriesID)
				}
			}
			if tt.wantGuess {
				if len(hot.Guesses) != 1 || hot.Guesses[0].SeriesID != "7100000000000801" {
					t.Fatalf("guesses = %+v", hot.Guesses)
				}
			}
			if tt.wantBoard != "" {
				if len(hot.Boards) != 1 || hot.Boards[0].Name != tt.wantBoard {
					t.Fatalf("boards = %+v", hot.Boards)
				}
				if !tt.wantTopic && (len(hot.Boards[0].Items) != 1 || hot.Boards[0].Items[0].Title == "") {
					t.Fatalf("board items = %+v", hot.Boards[0].Items)
				}
			}
			if tt.wantTopic {
				if len(hot.Boards) != 1 || len(hot.Boards[0].Topics) != 1 {
					t.Fatalf("topic board = %+v", hot.Boards)
				}
				if hot.Boards[0].Topics[0].Query != "测试" || hot.Boards[0].Topics[0].Heat != "123万热度" {
					t.Fatalf("topic = %+v", hot.Boards[0].Topics[0])
				}
			}
		})
	}
}
''')

for path in (
    "sdk/anonymous_decode_test.go",
    "sdk/errors.go",
    "sdk/device.go",
    "sdk/client.go",
    "sdk/reset.go",
    "sdk/media.go",
    "sdk/profile_diagnostic_test.go",
    "sdk/errors_test.go",
    "sdk/catalog_test.go",
    "internal/protocol/hot_search_flexible_test.go",
    "bindings/internal/dispatch/dispatch.go",
    "bindings/internal/dispatch/dispatch_test.go",
):
    subprocess.run(["gofmt", "-w", str(ROOT / path)], check=True)

print("Patched openhongguo source with structured HTTP/business and anonymous-profile diagnostics.")
