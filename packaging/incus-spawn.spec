Name:           incus-spawn
Version:        @VERSION@
Release:        1%{?dist}
Summary:        Safe sandboxes for AI coding agents
License:        Apache-2.0
URL:            https://github.com/Sanne/incus-spawn
Source0:        incus-spawn-linux-amd64
Source1:        git-remote-isx
Source2:        incus-spawn-linux-aarch64
Source3:        isx-proxy-linux-amd64
Source4:        isx-proxy-linux-aarch64

ExclusiveArch:  x86_64 aarch64

%global debug_package %{nil}

Requires:       openssl
Recommends:     incus
Recommends:     btrfs-progs

%description
isx gives each AI coding agent a Linux machine of its own: an Incus system
container or a KVM virtual machine, branched instantly from a template.
A proxy on the host adds the agent's credentials to its requests, so the
machine holds none. Everything runs on your own computer.

%prep

%build

%install
mkdir -p %{buildroot}%{_bindir}
%ifarch x86_64
install -m 755 %{SOURCE0} %{buildroot}%{_bindir}/isx
install -m 755 %{SOURCE3} %{buildroot}%{_bindir}/isx-proxy
%endif
%ifarch aarch64
install -m 755 %{SOURCE2} %{buildroot}%{_bindir}/isx
install -m 755 %{SOURCE4} %{buildroot}%{_bindir}/isx-proxy
%endif

install -m 755 %{SOURCE1} %{buildroot}%{_bindir}/git-remote-isx

mkdir -p %{buildroot}%{_datadir}/bash-completion/completions
mkdir -p %{buildroot}%{_datadir}/zsh/site-functions
mkdir -p %{buildroot}%{_datadir}/fish/vendor_completions.d
%{buildroot}%{_bindir}/isx completion bash > %{buildroot}%{_datadir}/bash-completion/completions/isx
%{buildroot}%{_bindir}/isx completion zsh  > %{buildroot}%{_datadir}/zsh/site-functions/_isx
%{buildroot}%{_bindir}/isx completion fish > %{buildroot}%{_datadir}/fish/vendor_completions.d/isx.fish

%files
%{_bindir}/isx
%{_bindir}/isx-proxy
%{_bindir}/git-remote-isx
%{_datadir}/bash-completion/completions/isx
%{_datadir}/zsh/site-functions/_isx
%{_datadir}/fish/vendor_completions.d/isx.fish

%changelog
@CHANGELOG@
