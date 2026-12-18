package com.robothy.s3.rest.netty;

import java.util.function.Supplier;

/**
 * Lets {@linkplain LocalS3HttpMessageHandler} handle a request once the router has named its operation, e.g. holds the
 * requests off while the service is reset. Called on the thread that handles the request, so it must be thread-safe.
 */
public interface RequestGate {

  /**
   * Lets every request through at once.
   */
  RequestGate OPEN = new RequestGate() {
    @Override
    public <T> T pass(String operation, Supplier<T> handling) {
      return handling.get();
    }
  };

  /**
   * Handle a request once the gate lets it through.
   *
   * @param operation the operation that the router named, see {@linkplain OperationHandler}.
   * @param handling injects the fault of the request, if any, and handles it.
   * @return what {@code handling} returns.
   */
  <T> T pass(String operation, Supplier<T> handling);

}
