// SPDX-License-Identifier: MIT
pragma solidity ^0.8.24;

/// Holds ERC-20 deposits. No owner, no admin, no upgrade, no pause, no fees, no rewards:
/// only the address that deposited can withdraw, and only to itself. UNAUDITED.
contract TokenVault {
    mapping(address token => mapping(address user => uint256)) public balanceOf;
    bool private locked;

    event Deposit(address indexed token, address indexed user, uint256 amount);
    event Withdraw(address indexed token, address indexed user, uint256 amount);

    modifier nonReentrant() {
        require(!locked, "reentrancy");
        locked = true;
        _;
        locked = false;
    }

    function deposit(address token, uint256 amount) external nonReentrant {
        require(token.code.length > 0, "not a contract");
        uint256 before = _held(token);
        _call(token, abi.encodeWithSelector(0x23b872dd, msg.sender, address(this), amount)); // transferFrom
        uint256 received = _held(token) - before; // handles fee-on-transfer tokens
        require(received > 0, "nothing received");
        balanceOf[token][msg.sender] += received;
        emit Deposit(token, msg.sender, received);
    }

    function withdraw(address token, uint256 amount) external nonReentrant {
        require(amount > 0, "zero");
        balanceOf[token][msg.sender] -= amount; // reverts if more than your deposit
        _call(token, abi.encodeWithSelector(0xa9059cbb, msg.sender, amount)); // transfer
        emit Withdraw(token, msg.sender, amount);
    }

    function _held(address token) private view returns (uint256) {
        (bool ok, bytes memory data) = token.staticcall(abi.encodeWithSelector(0x70a08231, address(this)));
        require(ok && data.length >= 32, "balance failed");
        return abi.decode(data, (uint256));
    }

    /// Accepts tokens that return nothing (such as USDT on Ethereum) as well as true.
    function _call(address token, bytes memory payload) private {
        (bool ok, bytes memory data) = token.call(payload);
        require(ok && (data.length == 0 || abi.decode(data, (bool))), "token call failed");
    }
}
