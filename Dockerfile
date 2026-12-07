FROM ubuntu:24.04

RUN apt-get update && apt-get install -y --no-install-recommends \
      software-properties-common ca-certificates curl gnupg git \
      python3 python3-pip postgresql-client \
    && mkdir -p /etc/apt/keyrings \
    && curl -fsSL https://packages.adoptium.net/artifactory/api/gpg/key/public \
      | gpg --dearmor -o /etc/apt/keyrings/adoptium.gpg \
    && echo "deb [signed-by=/etc/apt/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb $(. /etc/os-release && echo $VERSION_CODENAME) main" \
      > /etc/apt/sources.list.d/adoptium.list \
    && apt-get update \
    && apt-get install -y --no-install-recommends temurin-21-jdk graphviz libgomp1 \
    && rm -rf /var/lib/apt/lists/*

ENV JAVA_HOME=/usr/lib/jvm/temurin-21-jdk-amd64
ENV PATH="${JAVA_HOME}/bin:${PATH}"

# SUMO is built from the release source instead of installed from ppa:sumo/stable: the PPA only
# keeps its latest release, while the native library must match the libsumo Java bindings
# pinned in build.gradle.kts (the evaluation checks this at start-up). Change both together.
# Only libsumo, its Java bindings and the command-line tools are built: no GUI, netedit, FMI,
# Python/C# bindings or Parquet output.
ARG SUMO_VERSION=1.25.0
ARG SUMO_SHA256=db9dbc5249905bbbff6b6afc2a405f644dd218265c4381d13f3afcadf4e4c943
RUN apt-get update && apt-get install -y --no-install-recommends \
      cmake g++ make swig libxerces-c-dev python3-dev \
    && curl -fsSL "https://sumo.dlr.de/releases/${SUMO_VERSION}/sumo-src-${SUMO_VERSION}.tar.gz" \
      -o /tmp/sumo-src.tar.gz \
    && echo "${SUMO_SHA256}  /tmp/sumo-src.tar.gz" | sha256sum -c - \
    && tar -xzf /tmp/sumo-src.tar.gz -C /opt \
    && mv "/opt/sumo-${SUMO_VERSION}" /opt/sumo \
    && cmake -S /opt/sumo -B /tmp/sumo-build -DCMAKE_BUILD_TYPE=Release \
      -DCHECK_OPTIONAL_LIBS=OFF -DNETEDIT=OFF -DFMI=OFF -DENABLE_PYTHON_BINDINGS=OFF \
      -DENABLE_CS_BINDINGS=OFF -DPARQUET=OFF -DTCMALLOC=OFF \
    && cmake --build /tmp/sumo-build --parallel "$(nproc)" \
    && test -f /opt/sumo/bin/liblibsumojni.so \
    && rm -rf /tmp/sumo-build /tmp/sumo-src.tar.gz /var/lib/apt/lists/*

ENV SUMO_HOME=/opt/sumo
ENV PATH="${SUMO_HOME}/bin:${PATH}"

RUN ln -s /opt/sumo/bin/liblibsumojni.so /usr/lib/liblibsumojni.so

RUN pip3 install --break-system-packages --ignore-installed --no-cache-dir \
    matplotlib \
    numpy \
    pandas \
    scipy \
    lightgbm \
    polars \
    connectorx \
    graphviz \
    psycopg2-binary \
    pyarrow \
    scikit-learn \
    optuna

# Clone repository into the image
ARG REPO_URL=https://github.com/tudo-aqua/stars-coverage-significance
WORKDIR /app
RUN git clone ${REPO_URL}

ARG STARS_REPO_URL=https://github.com/tudo-aqua/stars
RUN git clone -b coverage-significance ${STARS_REPO_URL}

WORKDIR /app/stars-coverage-significance
RUN chmod +x ./gradlew

RUN ./gradlew assemble

