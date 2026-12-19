# Build image for the Tailscale fork: JDK 17, Android command-line tools,
# Go and gomobile. The SDK itself lives in the repository under
# .tmp/android-sdk so AGP downloads survive between container runs.
FROM eclipse-temurin:17-jdk-noble

ARG CMDLINE_TOOLS=17093898
ARG CMDLINE_TOOLS_SHA1=004febf4fc1c08a429c3a8bb9811ce5b48c69652
ARG GO_VERSION=1.27.5
ARG GO_SHA256=174b28eaedab04ef98bf14ee72d24122d14f66fcde618c76028b61d9f88fff91
ARG GOMOBILE_COMMIT=8278c22f72ca5265d495839eebb0f0512978cd6e

ENV DEBIAN_FRONTEND=noninteractive

RUN apt-get update \
    && apt-get install --yes --no-install-recommends bash curl git unzip python3 ca-certificates \
    && rm -rf /var/lib/apt/lists/*

RUN curl -fsSL "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS}_latest.zip" -o /tmp/clt.zip \
    && echo "${CMDLINE_TOOLS_SHA1}  /tmp/clt.zip" | sha1sum -c - \
    && mkdir -p /opt/cmdline-tools \
    && unzip -q /tmp/clt.zip -d /opt/cmdline-tools \
    && mv /opt/cmdline-tools/cmdline-tools /opt/cmdline-tools/latest \
    && rm /tmp/clt.zip

RUN curl -fsSL "https://go.dev/dl/go${GO_VERSION}.linux-amd64.tar.gz" -o /tmp/go.tgz \
    && echo "${GO_SHA256}  /tmp/go.tgz" | sha256sum -c - \
    && tar -C /usr/local -xzf /tmp/go.tgz \
    && rm /tmp/go.tgz

ENV GOPATH=/opt/gopath \
    PATH=/opt/gopath/bin:/usr/local/go/bin:/opt/cmdline-tools/latest/bin:$PATH

RUN go install golang.org/x/mobile/cmd/gomobile@${GOMOBILE_COMMIT} \
    && go install golang.org/x/mobile/cmd/gobind@${GOMOBILE_COMMIT} \
    && chmod -R a+rwX /opt/gopath

WORKDIR /workspace
