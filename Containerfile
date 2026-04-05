FROM fedora:43 AS powr-test

RUN dnf install -y --setopt=install_weak_deps=False \
        curl \
        git \
        diffutils \
        python3 \
        libatomic \
    && dnf clean all

RUN curl https://mise.run | sh
ENV PATH="/root/.local/bin:$PATH"

COPY mise.toml /powr/mise.toml
RUN mise trust /powr && mise install -C /powr

CMD ["/repo/test/run.sh"]
