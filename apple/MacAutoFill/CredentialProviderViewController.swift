// Vulti's AutoFill Credential Provider on the Mac. It exists so that
// Passwords > Export to app lists Vulti: the system then launches the
// app with the import (see CredentialExchange.swift), and this extension
// takes no part in it. It does not fill: the Mac's vault and quick store
// live outside its sandbox. A fill request says where Vulti fills today
// and closes.
import AuthenticationServices
import SwiftUI

final class CredentialProviderViewController: ASCredentialProviderViewController {
    override func loadView() {
        view = NSHostingView(rootView: NoFillView { [weak self] in
            self?.extensionContext.cancelRequest(withError: ASExtensionError(.userCanceled))
        })
    }

    override func prepareCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {}

    override func provideCredentialWithoutUserInteraction(for credentialRequest: ASCredentialRequest) {
        extensionContext.cancelRequest(withError: ASExtensionError(.userInteractionRequired))
    }

    override func prepareInterfaceToProvideCredential(for credentialRequest: ASCredentialRequest) {}
}

private struct NoFillView: View {
    let close: () -> Void

    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: "key").font(.system(size: 34)).foregroundStyle(.secondary)
            Text("Vulti doesn't fill here yet").font(.headline)
            Text("On this Mac, Vulti fills logins in Chrome, and Get on the Vulti app finds any login.")
                .multilineTextAlignment(.center)
                .foregroundStyle(.secondary)
            Button("Close", action: close).keyboardShortcut(.defaultAction)
        }
        .padding(24)
        .frame(width: 340)
    }
}
