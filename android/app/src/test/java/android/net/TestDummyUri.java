package android.net;

import android.os.Parcel;

/** Concrete package-private subclass for Unsafe allocation in pure-JVM DataSpec tests. */
public final class TestDummyUri extends Uri {
    @Override public boolean isHierarchical() { return true; }
    @Override public boolean isRelative() { return false; }
    @Override public String getScheme() { return "https"; }
    @Override public String getSchemeSpecificPart() { return "//example.com/live.ts"; }
    @Override public String getEncodedSchemeSpecificPart() { return "//example.com/live.ts"; }
    @Override public String getAuthority() { return "example.com"; }
    @Override public String getEncodedAuthority() { return "example.com"; }
    @Override public String getUserInfo() { return null; }
    @Override public String getEncodedUserInfo() { return null; }
    @Override public String getHost() { return "example.com"; }
    @Override public int getPort() { return -1; }
    @Override public String getPath() { return "/live.ts"; }
    @Override public String getEncodedPath() { return "/live.ts"; }
    @Override public String getQuery() { return null; }
    @Override public String getEncodedQuery() { return null; }
    @Override public String getFragment() { return null; }
    @Override public String getEncodedFragment() { return null; }
    @Override public java.util.List<String> getPathSegments() { return java.util.Collections.singletonList("live.ts"); }
    @Override public String getLastPathSegment() { return "live.ts"; }
    @Override public Uri.Builder buildUpon() { throw new UnsupportedOperationException(); }
    @Override public int compareTo(Uri o) { return 0; }
    @Override public String toString() { return "https://example.com/live.ts"; }
    @Override public int describeContents() { return 0; }
    @Override public void writeToParcel(Parcel dest, int flags) {}
}
