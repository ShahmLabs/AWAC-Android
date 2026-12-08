package local.awac.monitor;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;

final class Gateway {
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;

    static URI origin(String value) {
        URI uri = URI.create(value.trim());
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
            throw new IllegalArgumentException("Expected an HTTPS origin");
        }
        return uri.resolve("/");
    }

    static Result resident(URI origin, String token) {
        return fetch(origin, token, "/api/ps", "models", "name");
    }

    static Result catalog(URI origin, String token) {
        return fetch(origin, token, "/v1/models", "data", "id");
    }

    private static Result fetch(URI origin, String token, String path, String key, String nameKey) {
        HttpsURLConnection connection = null;
        try {
            connection = (HttpsURLConnection) origin.resolve(path).toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(6000);
            connection.setRequestProperty("Accept", "application/json");
            if (!token.isEmpty()) {
                connection.setRequestProperty("Authorization", "Bearer " + token);
            }
            int status = connection.getResponseCode();
            if (status != 200) {
                return Result.httpError(status);
            }
            try (InputStream input = connection.getInputStream()) {
                return new Result(parse(input, key, nameKey), 0, 0);
            }
        } catch (SocketTimeoutException e) {
            return Result.error(R.string.endpoint_timed_out);
        } catch (SSLException e) {
            return Result.error(R.string.endpoint_tls);
        } catch (IOException e) {
            return Result.error(R.string.endpoint_network);
        } catch (JSONException e) {
            return Result.error(R.string.endpoint_response);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static List<Model> parse(InputStream input, String key, String nameKey)
            throws IOException, JSONException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (body.size() + read > MAX_RESPONSE_BYTES) {
                throw new JSONException("Model response exceeded maximum size");
            }
            body.write(buffer, 0, read);
        }
        JSONArray rows = new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8))
                .getJSONArray(key);
        List<Model> models = new ArrayList<>(rows.length());
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            Object name = row.get(nameKey);
            if (!(name instanceof String) || ((String) name).trim().isEmpty()) {
                throw new JSONException("Missing model name");
            }
            models.add(new Model((String) name, row.optString("device", ""),
                    row.optInt("context_length", -1), row.optLong("size_vram", -1)));
        }
        return models;
    }

    static final class Model {
        final String name;
        final String device;
        final int contextLength;
        final long vramBytes;

        Model(String name, String device, int contextLength, long vramBytes) {
            this.name = name;
            this.device = device;
            this.contextLength = contextLength;
            this.vramBytes = vramBytes;
        }
    }

    static final class Result {
        final List<Model> models;
        final int error;
        final int status;

        private Result(List<Model> models, int error, int status) {
            this.models = models;
            this.error = error;
            this.status = status;
        }

        static Result error(int message) {
            return new Result(Collections.emptyList(), message, 0);
        }

        static Result httpError(int status) {
            if (status == 401 || status == 403) {
                return error(R.string.endpoint_auth);
            }
            if (status == 429 || status == 503) {
                return error(R.string.endpoint_busy);
            }
            return new Result(Collections.emptyList(), R.string.endpoint_http, status);
        }
    }
}
