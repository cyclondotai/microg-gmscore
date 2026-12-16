# AdShield interoperability

The service reference is the AdsDynamite module 263500508 from GMS 26.45.31
(264531035). Module 253405702 is an older comparison point. The PAL JARs
are clients, and their bundled fallback behavior differs from the service.
Use the newer service when the two disagree.

## Discovery

The publisher loads `com.google.android.gms.ads.adshield.AdShieldCreatorImpl`
through a GMS package context in its own process. Google forwards to
`ChimeraAdShieldCreatorImpl` in AdsDynamite. microG exposes both class names
directly. The descriptors are `com.google.android.gms.ads.adshield.internal.IAdShieldCreator`
and `com.google.android.gms.ads.adshield.internal.IAdShieldClient`.
Object arguments are wrapped Binders except where noted. Framework types
are shared across loaders, while each loader has its own wrapper classes.

| Creator code | Inputs | Result |
| --- | --- | --- |
| 1 | Version string, context | Legacy client with advertising ID option enabled |
| 2 | Version string, context | Legacy client with that option disabled, as used by Pandora |
| 3 | Context, executor, protobuf bytes | Unified client initialized on the supplied executor |

The publisher bridge uses the SDK version resource to select an exact layout.
It does not download code. The SDK may shrink or rename the internal classes.
On lookup failure a legacy caller gets a client with unavailable signals to
avoid the writable JAR fallback. A unified caller gets a null Binder so it
can use its own current local implementation. Google's module does not need
the publisher's collector and can serve other clients too.

| PAL | Factory | Publisher collector | Config |
| --- | --- | --- | --- |
| 20.0.1 | zzfo | zzfn | Legacy string and flag |
| 20.2.0 | zzha | zzgz | zzm |
| 21.0.0 | zzhe | zzhd | zzm |
| 22.0.0 | zzhc | zzhb | zzm |
| 23.1.0 | zzhb | zzha | zzk |

These are internal names under `com.google.android.gms.internal.pal`.
PAL 20.0.1 uses creator 2 and client calls 8, 9, 12 and 14. In each of the
four newer versions above, the initialization code in `NonceLoader` disables
remote lookup and selects a local collector. The host tests use the same boolean
options and check which class loader owns the Binder. They also exercise the factory
directly with remote lookup enabled to cover creator 3. In this mode the
newer proxies support client calls 9, 12, 14 and 17. Direct factory coverage
does not imply the public nonce flow uses microG in those versions.

## Client transactions

| Code | Contract |
| --- | --- |
| 1 | Return the query parameter name `ms`. |
| 2, 3 | Set host and path strings, then compare both to a URI. Settings belong to one client. |
| 4, 5 | Check a URI host against domain suffixes, or replace them with a comma-separated string. Empty interior entries match every host. |
| 6 | Append an impression signal to a URI using a context. |
| 7 | Collect a context signal without additional data. |
| 8 | Collect a click signal with a string key. |
| 9 | Forward a MotionEvent. Copy it while unified PAL initializes because its deferred queue outlives the call. |
| 10 | Append a click signal, taking the key from the URI's `ai` query parameter. |
| 11 | Consume a string and boolean and return false, including for creator 1. |
| 12 | Collect a signal with context and optional bytes. PAL uses this for the nonce. |
| 13 | Collect an impression signal. |
| 14 | Collect a signal with context, view and activity. |
| 15 | Register a view. |
| 16 | Unhandled, as are unknown transaction numbers. |
| 17 | Collect a click signal with context, a wrapped key, view and activity. |
| 18, 19 | Check readiness immediately or wait for initialization. |
| 20 | Report the engine type, including -1 when unavailable. |

For 6 and 10, only a semicolon path on `ad.doubleclick.net` selects
`dc_ms`. Otherwise the query uses `ms`. Reject duplicates. Insert before
the first matching `adurl` parameter and preserve the redirect's encoded
bytes. Module 253405702 can match an apparent parameter inside a fragment.
Module 263500508 keeps fragments separate.

## Legacy collector initialization

PAL 20.0.1 writes `1658186039475.jar` into its cache and closes the file.
It then calls `Context.getClassLoader()` for the parent loader immediately
before constructing its DexClassLoader. On Android 14 and later the writable
file can cause a SecurityException. The newer SDKs set read-only permissions
on their own output file before writing its contents.

For the 20.0.1 constructor, microG supplies a temporary subdirectory of the
app's private cache. At the parent loader call it checks the length and
SHA-256 of the publisher's collector, opens a new file, marks it read-only
before writing the verified bytes and renames it over the temporary JAR.
The SDK loads its own collector. The directory is removed in a finally
block. Other threads and later uses of the retained context see the normal
publisher cache and application context. No code is downloaded or packaged
with microG. See [Android's dynamic code loading guidance](https://developer.android.com/about/versions/14/behavior-changes-14#safer-dynamic-code-loading).

The expected digest in `CollectorContext` comes from the collector produced
by the published `com.google.android.gms:play-services-pal:20.0.1` AAR
(SHA-256 `09f8e0e65f93bf99bfffec92e55dc207afa2309eae7f23ed9ee52136232fb48a`).
The host test checks the file at the DexClassLoader boundary. When evaluating
a new SDK, check its normal initialization first. Use its native read-only
path if available. Do not extend this adapter to an unknown file.

## Limits

A missing cache leaves PAL in its reduced collection mode. If verification
or file preparation fails, the SDK handles the extraction error in the
same constructor. Retrying could start a second set of workers and receivers. PAL initializes once per publisher process, so use a fresh process
for each comparison. The signal engine and encoding still depend on the
publisher's implementation. Without a compatible collector microG returns
empty signal strings, leaves valid URLs unchanged and reports unavailable
readiness. The offline nonce test verifies inclusion of a signal. Similar
lengths do not establish identical contents or ad-server acceptance. A
signed-in Pandora cold start on the signed phone image is a separate test.

## Error and fallback behavior

* A null legacy version is accepted. A missing or invalid context is an
  argument error. A missing SDK, missing version resource or stripped
  collector does not abort an otherwise valid legacy creator call.
* Requests with trailing data are rejected before dispatch for all three
  creators and client transactions 2–15 and 17. The no-argument calls
  accept trailing data, matching both reference modules.
* Unified callers must supply a context, executor and configuration. The
  four tested unified SDKs reject malformed protobufs. Unsupported layouts
  return null without interpreting the bytes.
* Some errors are deliberately less disruptive in microG. A wrapped null or
  wrong URI type gives false for matching or null for rewriting. Stock can
  throw. Collector errors such as requesting an impression on the main
  thread can leave the URI unchanged instead of propagating the exception.
* The legacy publisher collector ignores the version and advertising ID
  flag internally. Passing the flag through does not establish the same
  data collection behavior as either stock legacy engine.
