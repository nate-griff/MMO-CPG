using System.Net;
using System.Text;

namespace MmoCpg.Stardew.Core.Tests;

/// <summary>Records what was sent and answers with what the test set.</summary>
internal sealed class FakeVault : HttpMessageHandler
{
    public record Sent(string Method, string Url, string? Authorization, string? Key, byte[] Body)
    {
        public string Text => Encoding.UTF8.GetString(this.Body);
    }

    public List<Sent> Requests { get; } = new();
    public HttpStatusCode Status { get; set; } = HttpStatusCode.OK;
    public string Body { get; set; } = "{}";
    public string ContentType { get; set; } = "application/json";

    /// <summary>Whether answers carry X-Request-Keys, as the vault's do.</summary>
    public bool IsVault { get; set; } = true;

    public Exception? Failure { get; set; }

    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancel)
    {
        this.Requests.Add(new Sent(
            request.Method.Method,
            request.RequestUri!.ToString(),
            request.Headers.Authorization?.ToString(),
            request.Headers.TryGetValues("Idempotency-Key", out var keys) ? keys.Single() : null,
            request.Content is null ? Array.Empty<byte>() : await request.Content.ReadAsByteArrayAsync(cancel)));
        if (this.Failure is not null)
        {
            throw this.Failure;
        }
        var response = new HttpResponseMessage(this.Status)
        {
            Content = new StringContent(this.Body, Encoding.UTF8, this.ContentType),
        };
        if (this.IsVault)
        {
            response.Headers.Add("X-Request-Keys", "1");
        }
        return response;
    }
}
